package com.mobilellm.engine

import com.mobilellm.core.ConversationSeed
import com.mobilellm.core.GenStats
import com.mobilellm.core.ModelConversation
import com.mobilellm.core.ModelEvent
import com.mobilellm.core.ModelException
import com.mobilellm.core.ModelInput
import com.mobilellm.core.ModelSpec
import com.mobilellm.core.RawToolCall
import com.mobilellm.core.SeedMessage
import com.mobilellm.core.StopReason
import com.mobilellm.core.ToolReply
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** llama-server との会話。会話の中身はこちらで持ち、毎回すべて送る。前と同じ先頭部分は、エンジンが読み直さずに使う。 */
class LlamaServer(private val connect: () -> Wire, private val contextTokens: Int) {
    fun healthy(): Boolean = try { connect().use { it.ask("GET", "/health", null).first == 200 } } catch (e: IOException) { false }

    suspend fun open(spec: ModelSpec, seed: ConversationSeed): ModelConversation {
        val talk = Talk(spec, seed)
        if (seed.warm) try { talk.read() } catch (e: CancellationException) { throw e } catch (e: ModelException) { } // 先に読めなくても、返答のときに読む
        return talk
    }

    private inner class Talk(private val spec: ModelSpec, private val seed: ConversationSeed) : ModelConversation {
        private val messages = ArrayList<JsonObject>()
        /** 直前の呼び出しの番号。結果を、出された順に結び付ける。 */
        private var open = emptyList<String>()
        private var made = 0

        @Volatile override var tokenCount = 0
            private set
        @Volatile private var broken = false

        init {
            if (seed.system.isNotBlank()) messages += message("system", seed.system)
            for (m in seed.messages) when (m) {
                is SeedMessage.User -> messages += message("user", m.text)
                is SeedMessage.Model -> messages += model(m.text, m.calls)
                is SeedMessage.Tools -> messages += results(m.replies)
            }
        }

        private val names = seed.tools.mapNotNull { it.text("name") }

        private fun message(role: String, text: String) = buildJsonObject { put("role", role); put("content", text) }

        private fun model(text: String, calls: List<RawToolCall>): JsonObject {
            open = calls.map { "call_${made++}" }
            return buildJsonObject {
                put("role", "assistant"); put("content", text)
                if (calls.isNotEmpty()) put("tool_calls", buildJsonArray {
                    calls.forEachIndexed { i, c -> add(buildJsonObject { put("id", open[i]); put("type", "function"); put("function", buildJsonObject { put("name", c.name); put("arguments", (c.args ?: JsonObject(emptyMap())).toString()) }) }) }
                })
            }
        }

        private fun results(replies: List<ToolReply>) = replies.mapIndexed { i, r ->
            buildJsonObject { put("role", "tool"); put("tool_call_id", open.getOrNull(i) ?: "call_${made++}"); put("name", r.name); put("content", r.json) }
        }

        private fun request(all: List<JsonObject>, tokens: Int, more: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
            put("messages", JsonArray(all)); put("max_tokens", tokens); put("stream", true); put("cache_prompt", true)
            put("stream_options", buildJsonObject { put("include_usage", true) })
            if (seed.tools.isNotEmpty()) put("tools", buildJsonArray { seed.tools.forEach { t -> add(buildJsonObject { put("type", "function"); put("function", t) }) } })
            seed.sampling.let { s -> put("temperature", s.temperature); put("top_k", s.topK(spec)); put("top_p", s.topP); put("min_p", 0.0); s.seed?.let { put("seed", it) } }
            // 切り替えのないモデルでも、考えない設定なら考えをすぐ終わらせる
            put("chat_template_kwargs", buildJsonObject { put("enable_thinking", seed.thinkingTokens > 0) })
            put("reasoning_budget_tokens", seed.thinkingTokens)
            more()
        }

        /** 返答を作らずに、ここまでの会話を読ませておく。 */
        suspend fun read() = stream(request(messages, 0)).collect { if (it is ModelEvent.Finished) tokenCount = it.stats.contextTokens }

        override fun send(input: ModelInput, outputTokens: Int): Flow<ModelEvent> = kotlinx.coroutines.flow.flow {
            if (broken) throw ModelException.EngineBroken(IllegalStateException("中断した会話に送信した"))
            broken = true
            val all = messages + when (input) {
                is ModelInput.User -> listOf(message("user", input.text))
                is ModelInput.ToolResults -> results(input.replies)
            }
            val text = StringBuilder()
            try {
                stream(request(all, outputTokens), names).collect { e ->
                    if (e is ModelEvent.TextDelta) text.append(e.text)
                    if (e is ModelEvent.Finished) {
                        messages.clear(); messages += all; messages += model(text.toString(), e.calls)
                        tokenCount = e.stats.contextTokens
                        broken = false
                    }
                    emit(e)
                }
            } catch (e: ModelException.ContextFull) {
                broken = false // 読む前に断られただけで、会話は変わっていない
                throw e
            }
        }

        override suspend fun close() { broken = true }
    }

    /** 1回の生成。収集をやめると接続を閉じ、それを見てエンジンも止まる。 */
    private fun stream(body: JsonObject, tools: List<String> = emptyList()): Flow<ModelEvent> = channelFlow {
        val wire = withContext(Dispatchers.IO) { try { connect() } catch (e: IOException) { throw ModelException.EngineBroken(e) } }
        val reader = launch(Dispatchers.IO) {
            try {
                val (status, input) = wire.ask("POST", "/v1/chat/completions", body.toString())
                if (status != 200) throw refused(parse(input.readBytes().decodeToString()))
                val answer = Answer(contextTokens, tools)
                input.bufferedReader().useLines { lines ->
                    for (l in lines) {
                        val data = l.removePrefix("data:").takeIf { l.startsWith("data:") }?.trim() ?: continue
                        if (data == "[DONE]") break
                        answer.take(parse(data)).forEach { e -> send(e) }
                    }
                }
                answer.finish().forEach { e -> send(e) }
            } catch (e: ModelException) { throw e } catch (e: CancellationException) { throw e } catch (e: Exception) {
                ensureActive() // 中断で接続を閉じたときの失敗は、異常ではない
                throw ModelException.EngineBroken(e)
            }
        }
        try { reader.join() } finally { wire.close() }
    }

    /** 少しずつ届く返答を組み立てる。 */
    private class Answer(private val contextTokens: Int, tools: List<String>) {
        private val loose = LooseCalls(tools)
        private class Call { var name = ""; val args = StringBuilder() }
        private val calls = sortedMapOf<Int, Call>()
        private var reason: String? = null
        private var read = 0; private var written = 0

        fun take(o: JsonObject): List<ModelEvent> {
            o["error"]?.let { throw refused(o) }
            (o["usage"] as? JsonObject)?.let { read = it.int("prompt_tokens"); written = it.int("completion_tokens") }
            val choice = (o["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return emptyList()
            choice.text("finish_reason")?.let { reason = it }
            val delta = choice["delta"] as? JsonObject ?: return emptyList()
            for (c in (delta["tool_calls"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
                val to = calls.getOrPut(c.int("index")) { Call() }
                val f = c["function"] as? JsonObject ?: continue
                f.text("name")?.let { to.name += it }; f.text("arguments")?.let { to.args.append(it) }
            }
            return listOfNotNull(delta.text("reasoning_content")?.takeIf { it.isNotEmpty() }?.let { ModelEvent.ThoughtDelta(it) }, delta.text("content")?.let(loose::take)?.takeIf { it.isNotEmpty() }?.let { ModelEvent.TextDelta(it) })
        }

        fun finish(): List<ModelEvent> {
            val why = reason ?: throw EOFException("返答の途中で切れた")
            val stop = when { why != "length" -> StopReason.Complete; read + written >= contextTokens - 1 -> StopReason.ContextFull; else -> StopReason.OutputLimit }
            val (rest, more) = loose.finish()
            return listOfNotNull(rest.takeIf { it.isNotEmpty() }?.let { ModelEvent.TextDelta(it) }, ModelEvent.Finished(calls.values.map { RawToolCall(it.name, runCatching { Json.parseToJsonElement(it.args.toString()) as JsonObject }.getOrNull()) } + more, stop, GenStats(read, written, read + written)))
        }
    }

    private companion object {
        fun parse(s: String): JsonObject = try { Json.parseToJsonElement(s) as JsonObject } catch (e: Exception) { throw IOException("応答を読めない", e) }

        fun refused(o: JsonObject): ModelException {
            val e: JsonElement? = o["error"]
            if ((e as? JsonObject)?.text("type") == "exceed_context_size_error") return ModelException.ContextFull()
            return ModelException.EngineBroken(IOException("llama.cpp: " + ((e as? JsonObject)?.text("message") ?: "原因不明").take(300)))
        }

        fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
        fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull ?: 0

        /** HTTP の要求を1つ送り、状態の番号と本文を返す。 */
        fun Wire.ask(method: String, path: String, body: String?): Pair<Int, InputStream> {
            val bytes = body?.toByteArray() ?: ByteArray(0)
            output.write("$method $path HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
            output.flush()
            val from = input.buffered()
            val status = from.line().split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("応答を読めない")
            var pieces = false; var length = -1L
            while (true) {
                val h = from.line().lowercase(); if (h.isEmpty()) break
                if (h.startsWith("transfer-encoding:") && "chunked" in h) pieces = true
                if (h.startsWith("content-length:")) length = h.substringAfter(':').trim().toLong()
            }
            return status to if (pieces) Chunks(from) else if (length >= 0) Limited(from, length) else from
        }

        private fun InputStream.line(): String {
            val s = StringBuilder()
            while (true) { val c = read(); if (c < 0) throw EOFException("接続が切れた"); if (c == '\n'.code) return s.toString().trimEnd('\r'); s.append(c.toChar()); if (s.length > 8192) throw IOException("応答を読めない") }
        }

        private class Limited(private val from: InputStream, private var left: Long) : InputStream() {
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (left == 0L) return -1
                return from.read(b, off, minOf(len.toLong(), left).toInt()).also { if (it < 0) throw EOFException("接続が切れた"); left -= it }
            }
        }

        /** 長さを前に付けて小分けに届く本文。 */
        private class Chunks(private val from: InputStream) : InputStream() {
            private var left = 0L; private var first = true; private var over = false
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (left == 0L && !over) {
                    if (!first) from.line(); first = false
                    left = from.line().substringBefore(';').trim().toLongOrNull(16) ?: throw IOException("応答を読めない")
                    over = left == 0L
                }
                if (over) return -1
                return from.read(b, off, minOf(len.toLong(), left).toInt()).also { if (it < 0) throw EOFException("接続が切れた"); left -= it }
            }
        }
    }
}

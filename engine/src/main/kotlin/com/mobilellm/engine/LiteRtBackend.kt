@file:OptIn(ExperimentalApi::class)

package com.mobilellm.engine

import com.google.ai.edge.litertlm.*
import com.google.gson.Gson
import com.mobilellm.core.Compute
import com.mobilellm.core.ConversationSeed
import com.mobilellm.core.GenStats
import com.mobilellm.core.LoadedModel
import com.mobilellm.core.ModelBackend
import com.mobilellm.core.ModelConversation
import com.mobilellm.core.ModelEvent
import com.mobilellm.core.ModelException
import com.mobilellm.core.ModelInput
import com.mobilellm.core.ModelSpec
import com.mobilellm.core.RawToolCall
import com.mobilellm.core.SeedMessage
import com.mobilellm.core.StopReason
import com.mobilellm.core.ToolReply
import java.io.File
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel as Queue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * LiteRT-LM による推論。ライブラリの型と例外は、このファイルの外に出さない。
 * [find] はモデルのファイル名から実際の場所を返す。
 * [probe] は確認用。始まりと終わりの文字列で囲まれた出力を、思考と同じ扱いにする。[dropThoughts] で取り除く処理を強制できる。
 */
class LiteRtBackend(
    private val cacheDir: File,
    private val find: (String) -> File?,
    private val probe: Pair<String, String>? = null,
    private val dropThoughts: Boolean = false,
) : ModelBackend {
    /** ネイティブの呼び出しを集める専用のスレッド。中断の指示だけは、待たせないためここを通さない。 */
    private val native = Executors.newSingleThreadExecutor { Thread(it, "litertlm") }.asCoroutineDispatcher()

    override suspend fun load(spec: ModelSpec): LoadedModel = withContext(native) {
        val file = find(spec.fileName) ?: error("${spec.fileName} が見つかりません")
        // 生成したトークン数を知るために要る。終了理由だけでは、上限で切れたのか分からない
        ExperimentalFlags.enableBenchmark = true
        ExperimentalFlags.visualTokenBudget = if (spec.vision && spec.imageTokens > 0) spec.imageTokens else null
        val engine = Engine(EngineConfig(
            modelPath = file.path,
            backend = if (spec.compute == Compute.Gpu) Backend.GPU() else Backend.CPU(),
            visionBackend = if (!spec.vision) null else if (spec.compute == Compute.Gpu) Backend.GPU() else Backend.CPU(),
            maxNumTokens = spec.contextTokens,
            cacheDir = cacheDir.apply { mkdirs() }.path,
            speculativeDecodingConfig = if (spec.mtp) SpeculativeDecodingConfig(SpeculativeDecodingMode.ON) else null,
        ))
        engine.initialize()
        Loaded(engine, spec)
    }

    private inner class Loaded(private val engine: Engine, private val spec: ModelSpec) : LoadedModel {
        /** エンジンより先に必ず閉じる。[native] の上でだけ触る。 */
        private val opened = LinkedHashSet<Talk>()

        override suspend fun open(seed: ConversationSeed): ModelConversation = onNative {
            // 考えない設定でも、12B はまれに自分から考え始める。その分を後から取り除く処理は、
            // ライブラリの照合に失敗して異常終了するので使わない（LiteRT-LM 0.21.0、#5295）
            ExperimentalFlags.filterChannelContentFromKvCache = if (seed.thinkingTokens > 0 || dropThoughts) null else false
            val conversation = engine.createConversation(ConversationConfig(
                systemInstruction = Contents.of(seed.system),
                initialMessages = seed.messages.map { it.toMessage() },
                tools = seed.tools.map { tool(Declared(it.toString())) },
                // ライブラリの種の既定値は 0 で固定なので、決めていなければ毎回変える
                samplerConfig = seed.sampling.let { SamplerConfig(it.topK(spec), it.topP, it.temperature, it.seed ?: Random.nextInt(1, Int.MAX_VALUE)) },
                automaticToolCalling = false,
                channels = probe?.let { listOf(Channel("thought", "<|channel>thought\n", "<channel|>"), Channel("probe", it.first, it.second)) },
                prefillPrefaceOnInit = seed.warm,
                thinkingConfig = ThinkingConfig(enableThinking = seed.thinkingTokens > 0, thinkingTokenBudget = seed.thinkingTokens),
            ))
            Talk(conversation).also(opened::add)
        }

        override suspend fun close() = withContext(native) {
            opened.toList().forEach { it.closeNow() }
            engine.close()
        }

        private inner class Talk(private val conversation: Conversation) : ModelConversation {
            @Volatile override var tokenCount = 0
                private set

            /** 生成が最後まで進まなかった会話は、以後の送信がすべて失敗する。 */
            @Volatile private var broken = false

            override fun send(input: ModelInput, outputTokens: Int): Flow<ModelEvent> = flow {
                if (broken) throw ModelException.EngineBroken(IllegalStateException("中断した会話に送信した"))
                val messages = Queue<Message>(Queue.UNLIMITED)
                val ended = CompletableDeferred<Unit>()
                val calls = ArrayList<RawToolCall>()
                var started = false
                broken = true
                try {
                    withContext(native) {
                        started = true
                        try {
                            conversation.sendMessageStream(input.toMessage(), object : MessageCallback {
                                override fun onMessage(message: Message) { messages.trySend(message) }
                                override fun onDone() { ended.complete(Unit); messages.close() }
                                override fun onError(throwable: Throwable) { ended.complete(Unit); messages.close(classify(throwable)) }
                            }, maxOutputToken = outputTokens)
                        } catch (e: Exception) {
                            ended.complete(Unit) // 始まらなかったので、終わりの通知は来ない
                            throw classify(e)
                        }
                    }
                    for (m in messages) {
                        m.toolCalls.mapTo(calls) { it.toRaw() }
                        m.channels[THOUGHT]?.let { if (it.isNotEmpty()) emit(ModelEvent.ThoughtDelta(it)) }
                        m.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                            .let { if (it.isNotEmpty()) emit(ModelEvent.TextDelta(it)) }
                    }
                } catch (e: ModelException.ContextFull) {
                    broken = false // 送る前に断られただけで、会話は続けられる
                    throw e
                } finally {
                    // 止まる前に会話を閉じるとネイティブ側で落ちるので、必ず待つ
                    if (started && !ended.isCompleted) withContext(NonCancellable) {
                        runCatching { conversation.cancelProcess() }
                        ended.await()
                    }
                }
                val finished = onNative {
                    tokenCount = conversation.getTokenCount()
                    val info = conversation.getBenchmarkInfo()
                    val output = info.lastDecodeTokenCount
                    val stop = when {
                        output >= outputTokens -> StopReason.OutputLimit
                        tokenCount >= spec.contextTokens - 1 -> StopReason.ContextFull
                        else -> StopReason.Complete
                    }
                    ModelEvent.Finished(calls, stop, GenStats(info.lastPrefillTokenCount, output, tokenCount))
                }
                broken = false
                emit(finished)
            }

            override suspend fun close() = withContext(native) { closeNow() }

            fun closeNow() {
                if (opened.remove(this)) conversation.close()
            }
        }
    }

    private suspend fun <T> onNative(block: () -> T): T = withContext(native) {
        try { block() } catch (e: Exception) { throw classify(e) }
    }

    /** ツールの説明だけを渡す。実行は必ず core のループが行う。 */
    private class Declared(private val json: String) : OpenApiTool {
        override fun getToolDescriptionJsonString() = json
        override fun execute(paramsJsonString: String) = error("自動実行は使わない")
    }

    private companion object {
        val gson = Gson()
        const val THOUGHT = "thought"

        fun classify(e: Throwable): ModelException = when {
            e is ModelException -> e
            e.message.orEmpty().let { "RESOURCE_EXHAUSTED" in it || "Status Code: 8." in it } -> ModelException.ContextFull()
            else -> ModelException.EngineBroken(e)
        }

        /** 引数の数値は Gson 独自の型なので、いったん JSON の文字列に直す。 */
        fun ToolCall.toRaw() = RawToolCall(name, runCatching { Json.parseToJsonElement(gson.toJson(arguments)) as JsonObject }.getOrNull())

        fun RawToolCall.toCall(): ToolCall {
            @Suppress("UNCHECKED_CAST")
            val map = gson.fromJson(args?.toString() ?: "{}", Map::class.java) as Map<String, Any?>
            return ToolCall(name, map)
        }

        fun toolMessage(replies: List<ToolReply>) = Message.tool(Contents.of(replies.map { Content.ToolResponse(it.name, it.json) }))

        /** 画像は文章より前に置く。Gemma 4 の配布元が勧める順番。 */
        fun user(text: String, images: List<String>) =
            if (images.isEmpty()) Message.user(text) else Message.user(Contents.of(images.map { Content.ImageFile(it) } + Content.Text(text)))

        fun ModelInput.toMessage() = when (this) {
            is ModelInput.User -> user(text, images)
            is ModelInput.ToolResults -> toolMessage(replies)
        }

        fun SeedMessage.toMessage() = when (this) {
            is SeedMessage.User -> user(text, images)
            is SeedMessage.Model -> Message.model(if (text.isEmpty()) Contents.of(emptyList<Content>()) else Contents.of(text), calls.map { it.toCall() })
            is SeedMessage.Tools -> toolMessage(replies)
        }
    }
}

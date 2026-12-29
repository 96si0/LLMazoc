@file:OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)

package com.mobilellm.bench

import android.content.res.AssetManager
import com.google.ai.edge.litertlm.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** 設計の前提を確かめる: 会話の継続・複製・作り直し・中断・ツールの往復・文脈あふれ */
class DesignProbe(assets: AssetManager, private val emit: (String, JSONObject) -> Unit) {
    private val json = JSONObject(assets.open("cases.json").bufferedReader().readText())
    private val all = json.getJSONArray("cases").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
    private val long = all.first { it.getString("kind") == "extract_long" }.getString("prompt")
    private val sampler = SamplerConfig(topK = 1, topP = 1.0, temperature = 1.0)

    private fun conf(history: List<Message> = listOf(), tools: List<ToolProvider> = listOf()) = ConversationConfig(
        systemInstruction = Contents.of("あなたは携帯の操作を手伝うアシスタントです。短く答えてください。"),
        initialMessages = history, tools = tools, samplerConfig = sampler, automaticToolCalling = false,
        maxOutputToken = 120, thinkingConfig = ThinkingConfig(enableThinking = false, thinkingTokenBudget = 0),
    )

    private fun step(name: String, block: (JSONObject) -> Unit) {
        val r = JSONObject().put("step", name)
        val t0 = System.nanoTime()
        try { block(r) } catch (t: Throwable) { r.put("error", t.toString().take(400)) }
        emit("design", r.put("sec", (System.nanoTime() - t0) / 1e9))
    }

    private fun JSONObject.info(c: Conversation, m: Message? = null) {
        put("kv_tokens", c.getTokenCount())
        val b = c.getBenchmarkInfo()
        put("prefill", b.lastPrefillTokenCount).put("decoded", b.lastDecodeTokenCount)
        if (m != null) put("text", m.toString().take(160)).put("finish", m.finishReason ?: "null")
    }

    fun run(engine: Engine, toolOnly: Boolean = false) {
        if (toolOnly) return toolRound(engine)
        lateinit var base: Conversation
        step("create") { base = engine.createConversation(conf()) }
        step("turn1_long") { r -> r.info(base, base.sendMessage(long)) }
        step("turn2_short") { r -> r.info(base, base.sendMessage("予約した店の名前だけを答えてください。")) }
        lateinit var copy: Conversation
        step("clone") { r -> copy = base.clone(); r.put("kv_tokens", copy.getTokenCount()) }
        step("clone_turn") { r -> r.info(copy, copy.sendMessage("電話番号だけを答えてください。")) }
        step("base_after_clone") { r -> r.info(base, base.sendMessage("支払額だけを答えてください。")) }
        copy.close()

        step("cancel") { r ->
            val latch = CountDownLatch(1); val sb = StringBuilder()
            base.sendMessageStream("散歩の効用を300字で説明してください。", object : MessageCallback {
                override fun onMessage(message: Message) { sb.append(message) }
                override fun onDone() { r.put("end", "done"); latch.countDown() }
                override fun onError(throwable: Throwable) { r.put("end", throwable.toString()); latch.countDown() }
            })
            Thread.sleep(2000)
            val t = System.nanoTime(); base.cancelProcess()
            r.put("ended", latch.await(10, TimeUnit.SECONDS)).put("cancel_ms", (System.nanoTime() - t) / 1e6)
            r.put("partial", sb.toString().take(80)).put("kv_tokens", base.getTokenCount())
        }
        step("after_cancel") { r -> r.info(base, base.sendMessage("予約した店の名前だけを答えてください。")) }
        base.close()

        // 中断対策: 複製の側で生成し、中断したら複製だけを捨てて元の会話を続ける
        step("checkpoint_cancel") { r ->
            engine.createConversation(conf()).use { keep ->
                keep.sendMessage(long)
                val work = keep.clone()
                val latch = CountDownLatch(1)
                work.sendMessageStream("散歩の効用を300字で説明してください。", object : MessageCallback {
                    override fun onMessage(message: Message) {}
                    override fun onDone() = latch.countDown()
                    override fun onError(throwable: Throwable) = latch.countDown()
                })
                Thread.sleep(1500); work.cancelProcess(); latch.await(10, TimeUnit.SECONDS); work.close()
                r.info(keep, keep.sendMessage("予約した店の名前だけを答えてください。"))
            }
        }
        step("rebuild") { r ->
            engine.createConversation(conf(listOf(Message.user(long), Message.model("承知しました。")))).use { c ->
                r.info(c, c.sendMessage("予約した店の名前だけを答えてください。"))
            }
        }
        toolRound(engine)
        overflow(engine)
    }

    private fun toolRound(engine: Engine) {
        val specs = json.getJSONArray("tools").let { a -> (0 until a.length()).map { a.getJSONObject(it).toString() } }
        step("tool_round") { r ->
            val tools = specs.map { tool(object : OpenApiTool {
                override fun getToolDescriptionJsonString() = it
                override fun execute(paramsJsonString: String) = "{}"
            }) }
            engine.createConversation(conf(tools = tools)).use { c ->
                val t = System.nanoTime()
                val m = c.sendMessage("「合宿」についてのメモを探して、集合時刻を教えて")
                r.put("call", m.toolCalls.toString()).put("call_s", (System.nanoTime() - t) / 1e9)
                val call = m.toolCalls.first()
                val a = c.sendMessage(Message.tool(Contents.of(Content.ToolResponse(call.name,
                    """{"ok":true,"notes":[{"title":"合宿の予定","text":"3月14日 集合 7:45 駅前。持ち物は寝袋。"}]}"""))))
                r.info(c, a)
            }
        }
    }

    private fun overflow(engine: Engine) {
        step("overflow") { r ->
            engine.createConversation(conf()).use { c ->
                for (i in 1..6) {
                    val t = System.nanoTime()
                    val m = try { c.sendMessage(long) } catch (t: Throwable) { 
                        r.put("fail_at", i).put("fail", t.toString().take(120))
                        r.info(c, c.sendMessage("予約した店の名前だけを答えてください。")); return@use
                     }
                    r.put("turn$i", "${c.getTokenCount()} ${m.finishReason}")
                    emit("design", JSONObject().put("step", "fill$i").put("sec", (System.nanoTime() - t) / 1e9)
                        .put("kv_tokens", c.getTokenCount()).put("text", m.toString().take(80)))
                }
            }
        }
    }
}

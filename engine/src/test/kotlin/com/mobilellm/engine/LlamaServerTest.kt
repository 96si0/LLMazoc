package com.mobilellm.engine

import com.mobilellm.core.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*

class LlamaServerTest {
    private class Fake(override val input: InputStream, val end: () -> Unit = {}) : Wire {
        override val output = ByteArrayOutputStream()
        var closed = false
        override fun close() { closed = true; end(); input.close() }
        val body get() = Json.parseToJsonElement(output.toString(Charsets.UTF_8).substringAfter("\r\n\r\n")).jsonObject
    }
    private val wires = ArrayList<Fake>()
    private fun server(vararg replies: String, context: Int = 4096): LlamaServer { val left = ArrayDeque(replies.toList()); return LlamaServer({ Fake(left.removeFirst().byteInputStream()).also(wires::add) }, context) }

    /** 本物と同じく、小分けにして返す。区切りは行の途中にも来る。 */
    private fun stream(vararg data: String): String {
        val all = data.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
        return "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" + all.toByteArray().toList().chunked(17).joinToString("") { "${it.size.toString(16)}\r\n${String(it.toByteArray(), Charsets.ISO_8859_1)}\r\n" } + "0\r\n\r\n"
    }
    private val spec = ModelSpec("m", "m", "m.gguf", Compute.Cpu, false, Limits.Gemma12B, engine = EngineKind.LlamaCpp)
    private fun usage(p: Int, c: Int) = """{"choices":[],"usage":{"prompt_tokens":$p,"completion_tokens":$c}}"""

    @Test fun ツールの呼び出しを組み立て_結果を同じ番号で返す() = runBlocking {
        val s = server(
            stream("""{"choices":[{"delta":{"reasoning_content":"hm"}}]}""", """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"set_timer","arguments":"{\"min"}}]}}]}""",
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"utes\":3}"}}]}}]}""", """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""", usage(50, 9)),
            stream("""{"choices":[{"delta":{"content":"OK"}}]}""", """{"choices":[{"delta":{},"finish_reason":"stop"}]}""", usage(70, 2)))
        val talk = s.open(spec, ConversationSeed("sys", listOf(buildJsonObject { put("name", "set_timer") }), emptyList()))
        val first = talk.send(ModelInput.User("3 min"), 100).toList()
        assertEquals(ModelEvent.ThoughtDelta("hm"), first[0])
        val end = first.last() as ModelEvent.Finished
        assertEquals(listOf(RawToolCall("set_timer", buildJsonObject { put("minutes", 3) })), end.calls); assertEquals(59, talk.tokenCount)
        assertEquals("OK", (talk.send(ModelInput.ToolResults(listOf(ToolReply("set_timer", "{}"))), 100).toList()[0] as ModelEvent.TextDelta).text)
        val sent = wires[1].body.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("system", "user", "assistant", "tool"), sent.map { it.getValue("role").jsonPrimitive.content })
        assertEquals(sent[2].getValue("tool_calls").jsonArray[0].jsonObject["id"], sent[3]["tool_call_id"])
        assertTrue(wires.all { it.closed })
    }

    @Test fun 入りきらないときは会話を続けられ_途中で切れたら異常にする() = runBlocking {
        val error = """{"error":{"code":400,"message":"big","type":"exceed_context_size_error"}}"""
        val s = server("HTTP/1.1 400 Bad Request\r\nContent-Length: ${error.length}\r\n\r\n$error", stream("""{"choices":[{"delta":{"content":"a"},"finish_reason":"length"}]}""", usage(90, 9)), "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\ndat", context = 100)
        val talk = s.open(spec, ConversationSeed("", emptyList(), emptyList()))
        assertFailsWith<ModelException.ContextFull> { talk.send(ModelInput.User("x"), 10).toList() }
        assertEquals(StopReason.ContextFull, (talk.send(ModelInput.User("y"), 10).toList().last() as ModelEvent.Finished).stop)
        assertEquals(1, wires[1].body.getValue("messages").jsonArray.size)
        assertFailsWith<ModelException.EngineBroken> { talk.send(ModelInput.User("z"), 10).toList() }
        assertFailsWith<ModelException.EngineBroken> { talk.send(ModelInput.User("z"), 10).toList() }; Unit
    }

    @Test fun 受け取るのをやめると_接続を閉じる() = runBlocking {
        val far = PipedOutputStream(); val near = PipedInputStream(far)
        val body = "data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n"
        far.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n${body.length.toString(16)}\r\n$body\r\n".toByteArray()); far.flush()
        val wire = Fake(near) { far.close() } // 本物の接続と同じく、閉じたら待ちを解く
        val talk = LlamaServer({ wire }, 4096).open(spec, ConversationSeed("", emptyList(), emptyList()))
        withTimeout(5000) { assertEquals(ModelEvent.TextDelta("a"), talk.send(ModelInput.User("x"), 10).first()) }
        assertTrue(wire.closed)
    }

    @Test fun 記号のない呼び出しも読み取り_作り話は捨てる() {
        fun run(s: String) = LooseCalls(listOf("search_notes", "set_timer")).let { l -> val shown = s.chunked(3).joinToString("") { l.take(it) }; val (rest, calls) = l.finish(); (shown + rest) to calls }
        val q = "<|\"|>"
        val (text, calls) = run("探します。\nsearch_notes{query:${q}合宿, 3月$q}\n見つかりませんでした。\ncall:set_timer{minutes:3}")
        assertEquals("探します。\n", text)
        assertEquals(listOf(RawToolCall("search_notes", buildJsonObject { put("query", "合宿, 3月") }), RawToolCall("set_timer", buildJsonObject { put("minutes", 3) })), calls)
        assertEquals(listOf(RawToolCall("search_notes", null)), run("search_notes{query:${q}合").second, "途中で切れたら、引数なしとは区別する")
        for (plain in listOf("search_notes は探す道具です。", "例: search_notes{x:1}", "other{a:1}", "search_no", "")) assertEquals(plain to emptyList(), run(plain))
    }
}

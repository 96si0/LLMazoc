package com.mobilellm.core

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource

/** 答えを自分で確かめて直す繰り返し。 */
class ReviewTest {
    private fun limits(n: Int) = Limits.Gemma12B.copy(reviews = n)

    /** 画面に最後に残る文章。 */
    private fun List<TurnEvent>.shown(): String {
        val steps = LinkedHashMap<Int, String>()
        for (e in this) when (e) {
            is TurnEvent.TextDelta -> steps[e.step] = steps[e.step].orEmpty() + e.text
            is TurnEvent.Withdrawn -> steps.remove(e.step)
            else -> {}
        }
        return steps.values.joinToString("|")
    }

    @Test fun 直すところがなければ1回で終える() = runTest {
        val r = Rig(say("8です"), say("変更なし"), limits = limits(3))
        val e = r.run(this)
        assertEquals(TurnEnd.Completed("8です", false), e.end)
        assertEquals("8です", e.shown())
        assertEquals(2, r.context.inputs.size)
        assertEquals(1, r.context.committed)
    }

    @Test fun 直した答えに替えて確かめ直し過程も残す() = runTest {
        val r = Rig(Reply("7です", thought = "ざっと計算"), Reply("8です", thought = "検算すると違う"), say("「変更なし」。"), limits = limits(3))
        val e = r.run(this)
        assertEquals("8です", e.end.text)
        assertEquals("8です", e.shown())
        for (s in listOf("ざっと計算", "検算すると違う", "7です", "見直し 2回目")) assertContains(r.store.thought!!, s)
        assertFalse("変更なし" in e.shown())
    }

    @Test fun 考えが途中で切れたら続きから考えさせる() = runTest {
        fun asked(r: Rig, i: Int) = (r.context.inputs[i] as ModelInput.User).text
        val lim = limits(3).copy(thinkingTokens = 1000)
        val long = "前置き\n" + "あ".repeat(2000) + "\nここまでで10通り"
        // 1回目は切れ、2回目は切れずに答えが変わり、3回目は別のやり方で確かめる
        val r = Rig(Reply("10", thought = long, outputTokens = 1002), Reply("16", thought = "残りは6通り", outputTokens = 300), Reply("変更なし", thought = "式で確認", outputTokens = 200), limits = lim)
        assertEquals("16", r.run(this).end.text)
        assertContains(asked(r, 1), "ここまでで10通り"); assertFalse("前置き" in asked(r, 1)); assertTrue(asked(r, 1).length < 1900)
        assertContains(asked(r, 2), "別のやり方")
        assertContains(r.store.thought!!, "続きを考える")
        // 同じ答えでも、考え終わっていなければ続ける。熱いときも、続きだけは回数の上限まで考える
        val s = Rig(Reply("10", thought = "a", outputTokens = 1001), Reply("10", thought = "b", outputTokens = 1001), Reply("16", thought = "c", outputTokens = 90), say("変更なし"), limits = lim)
        s.load.value = LoadLevel.Reduced
        assertEquals("16", s.run(this).end.text)
        assertEquals(3, s.context.inputs.size)
        // 答えが長いだけなら、切れたとはみなさない
        val t = Rig(Reply("長".repeat(1200), thought = "a", outputTokens = 1100), say("変更なし"), limits = lim)
        t.run(this); assertContains(asked(t, 1), "別のやり方")
    }

    @Test fun 回数の上限で終える() = runTest {
        val r = Rig(say("1"), say("2"), say("3"), say("4"), limits = limits(2))
        assertEquals("1", r.run(this).end.text, "毎回違う答えなら、元の答えのままにする")
        assertEquals(3, r.context.inputs.size)
        assertEquals(1, r.context.discarded)
    }

    @Test fun 最後まで考えた答えは確かめ直して同じになったときだけ替える() = runTest {
        val lim = limits(3).copy(thinkingTokens = 1000)
        fun done(t: String) = Reply(t, thought = "考え", outputTokens = 300)
        fun cut(t: String) = Reply(t, thought = "途中", outputTokens = 1001)
        // 考えの途中で書いた別の答えでは替えない。続きを考えて元の答えになれば、そこで終える
        val a = Rig(done("1回"), cut("2回"), done("1回"), limits = lim)
        assertEquals("1回", a.run(this).end.text)
        // 続きを考えても違うなら、もう一度確かめる
        assertEquals("2回", Rig(done("1回"), cut("2回"), done("2回"), done("2回"), limits = lim).run(this).end.text)
        val b = Rig(done("1回"), cut("2回"), done("2回"), limits = limits(2).copy(thinkingTokens = 1000))
        val e = b.run(this)
        assertEquals("1回", e.end.text); assertEquals("1回", e.shown()); assertEquals(1, b.context.discarded)
    }

    @Test fun 前の答えに戻ったら打ち切る() = runTest {
        val r = Rig(say("A"), say("B"), say("A。"), say("B"), limits = limits(4))
        assertEquals("A", r.run(this).end.text)
        assertEquals(3, r.context.inputs.size)
    }

    @Test fun 見直しが失敗しても答えは残る() = runTest {
        val bad = listOf(
            Reply(error = ModelException.EngineBroken()), Reply("途中", stop = StopReason.OutputLimit), use(SEARCH), say(""),
            Reply("遅い", takes = 9999.seconds), say("search_notes{query:x} を使います"),
        )
        for (b in bad) {
            val r = Rig(say("答え"), b, limits = limits(2))
            val e = r.run(this)
            assertEquals(TurnEnd.Completed("答え", false), e.end)
            assertEquals("答え", e.shown())
            assertEquals(1, r.context.discarded, "途中の会話状態を使い回してはいけない")
        }
        // 入りきらず、送る前に断られただけなら、会話状態は使える
        val r = Rig(say("答え"), Reply(error = ModelException.ContextFull()), limits = limits(2))
        assertEquals("答え", r.run(this).end.text)
        assertEquals(1, r.context.committed)
    }

    @Test fun 見直しの途中で中断しても答えは残る() = runTest {
        val r = Rig(say("答え"), Reply(hang = true), limits = limits(2))
        val job = launch { r.loop(this@runTest).run(1, "依頼").toList() }
        testScheduler.advanceTimeBy(1000); job.cancel(); job.join()
        assertEquals(TurnEnd.Cancelled(CancelReason.User, "答え"), r.store.end)
    }

    @Test fun 書き込みの後と途切れた答えと熱いときは見直さない() = runTest {
        val a = Rig(use(ADD), say("追加しました"), limits = limits(2))
        assertEquals("追加しました", a.run(this).end.text)
        assertEquals(2, a.context.inputs.size)
        val b = Rig(Reply("長い", stop = StopReason.OutputLimit), limits = limits(2))
        assertTrue(assertIs<TurnEnd.Completed>(b.run(this).end).truncated)
        val c = Rig(say("1"), say("2"), say("3"), limits = limits(2))
        c.load.value = LoadLevel.Reduced
        assertEquals("1", c.run(this).end.text); assertEquals(3, c.context.inputs.size, "別の答えが出たら、熱くても確かめきる")
        val d = Rig(say("1"), say("変更なし"), limits = limits(2)); d.load.value = LoadLevel.Pause
        assertEquals("1", d.loop(this).run(1, "依頼", allowWhileHot = true).toList().end.text)
    }

    @Test fun 調べた後の答えは見直す() = runTest {
        val r = Rig(use(SEARCH), say("8時です"), say("9時です"), say("変更なし"), limits = limits(2))
        assertEquals("9時です", r.run(this).end.text)
        assertEquals(listOf(ToolState.Done), r.store.states)
    }

    @Test fun 変わりうることを調べずに答えたら一度だけ調べさせる() = runTest {
        for ((q, want) in listOf("いまの総理大臣は誰ですか" to true, "円の相場をWebで見て" to true, "今日の予定は" to false, "俳句を詠んで" to false, "最新のメモを見せて" to false, "調べて" to true))
            assertEquals(want, Claims.needsWeb(q), q)
        class Web(vararg replies: Reply) {
            val context = FakeContext(replies.toList())
            val tool = FakeTool(ResearchTools.webSearch)
            var blocked: String? = null
            suspend fun run(scope: kotlinx.coroutines.test.TestScope, files: List<FileRef> = emptyList()) = AgentLoop(context, ToolGate(ToolRegistry(listOf(tool))) { blocked }, FakeStore(), { true },
                kotlinx.coroutines.flow.MutableStateFlow(LoadLevel.Normal), Limits.GemmaE2B, scope.testTimeSource).run(1, "いまの首相は誰？", files = files).toList()
        }
        val find = call("web_search", """{"query":"首相"}""")
        val a = Web(say("古い人です"), use(find), say("新しい人です"))
        assertEquals("新しい人です", a.run(this).also { assertEquals("新しい人です", it.shown()) }.end.text)
        assertContains((a.context.inputs[0] as ModelInput.User).text, "web_search で調べて")
        // 言っても調べなければ、答えだけは返す
        val b = Web(say("古い人です"), say("やはり古い人です"))
        assertEquals("やはり古い人です", b.run(this).end.text)
        val c = Web(say("古い人です")).also { it.blocked = "切っています" }
        assertEquals("古い人です", c.run(this).end.text)
        assertEquals("書いてあります", Web(say("書いてあります")).run(this, listOf(FileRef("a", FileKind.Text, "/x", "本文", 2))).end.text)
    }

    @Test fun 書かれたURLを読まずに答えたら一度だけ読ませる() = runTest {
        assertEquals("https://e.com/a?b=1", Claims.url("これ（https://e.com/a?b=1）を読んで"))
        assertEquals("https://e.com/a", Claims.url("https://e.com/a。要約して")); assertEquals(null, Claims.url("URLって何"))
        suspend fun ask(blocked: String?, vararg replies: Reply): Pair<FakeContext, TurnEnd> {
            val context = FakeContext(replies.toList())
            val e = AgentLoop(context, ToolGate(ToolRegistry(listOf(FakeTool(ResearchTools.webSearch), FakeTool(ResearchTools.readPage)))) { blocked }, FakeStore(), { true },
                kotlinx.coroutines.flow.MutableStateFlow(LoadLevel.Normal), Limits.GemmaE2B, testTimeSource).run(1, "https://e.com/a を調べて").toList().end
            return context to e
        }
        val read = use(call("read_page", """{"page":"https://e.com/a","looking_for":"要点"}"""))
        val (a, end) = ask(null, say("読めません"), read, say("要点です"))
        assertEquals("要点です", end.text); assertContains((a.inputs[1] as ModelInput.User).text, "https://e.com/a を、")
        assertEquals("要点です", ask(null, read, say("要点です")).second.text)
        assertEquals("やはり読めません", ask(null, say("読めません"), say("やはり読めません")).second.text)
        assertEquals("読めません", ask("切っています", say("読めません")).second.text)
    }

    @Test fun 出典は記録に残りモデルには渡らない() = runTest {
        val tool = FakeTool(InitialTools.searchNotes) { ToolResult.Ok(kotlinx.serialization.json.JsonPrimitive("中身"), "題\nhttps://example.com/") }
        val r = Rig(use(SEARCH), say("はい"), search = tool)
        val e = r.run(this)
        assertEquals("題\nhttps://example.com/", e.filterIsInstance<TurnEvent.ToolRecord>().single().source)
        assertFalse("example" in r.context.results(1).single().json)
    }

    @Test fun 覚えると言って記憶しなければ言い直させる() = runTest {
        val kept = call("remember", """{"fact":"利用者は辛い物が苦手"}""")
        class Mind(vararg replies: Reply, text: String = "辛い物が苦手です。覚えておいて", blocked: String? = null) {
            val context = FakeContext(replies.toList()); val tool = FakeTool(MemoryTool.SPEC); private val text = text; private val blocked = blocked
            suspend fun run(scope: kotlinx.coroutines.test.TestScope) = AgentLoop(context, ToolGate(ToolRegistry(listOf(tool))) { blocked }, FakeStore(), { true },
                kotlinx.coroutines.flow.MutableStateFlow(LoadLevel.Normal), Limits.GemmaE2B, scope.testTimeSource).run(1, text).toList().end
        }
        val a = Mind(say("覚えておきます。"), use(kept), say("覚えました。"))
        assertEquals("覚えました。", a.run(this).text); assertEquals(1, a.tool.ran.size); assertContains((a.context.inputs[0] as ModelInput.User).text, "remember で")
        assertEquals(TurnEnd.Failed(FailReason.NotActed, "覚えておきます。"), Mind(say("覚えておきます。"), say("覚えておきます。")).run(this))
        assertIs<TurnEnd.Completed>(Mind(say("何を覚えますか？"), say("何を覚えますか？"), text = "覚えておいて").run(this))
        assertEquals("承知しました。", Mind(say("承知しました。"), blocked = "切っています").run(this).text) // 記憶を使わない設定
        for ((q, want) in listOf("妻の誕生日は5月3日。覚えておいてほしい" to true, "これは覚えといて。猫が好き" to true, "前に話したこと覚えてる？" to false, "単語を覚えるコツは？" to false, "この予定を覚えておいて" to false, "覚えていますか" to false))
            assertEquals(want, Claims.asksToRemember(q), q)
    }
}

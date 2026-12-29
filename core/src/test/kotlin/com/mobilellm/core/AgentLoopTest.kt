package com.mobilellm.core

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive

class AgentLoopTest {
    private fun failed(r: FailReason, text: String = "") = TurnEnd.Failed(r, text)
    private fun cancelled(r: CancelReason, text: String = "") = TurnEnd.Cancelled(r, text)
    private fun search(q: String) = call("search_notes", """{"query":"$q"}""")

    /** 依頼を始めて [until] だけ進め、利用者として中断する。 */
    private suspend fun TestScope.cancelAfter(rig: Rig, until: kotlin.time.Duration) {
        val job = launch { rig.loop(this@cancelAfter).run(1, "依頼").toList() }
        delay(until)
        job.cancel()
        job.join()
    }

    // --- 普通の流れ ---

    @Test fun 返答だけで終わる() = runTest {
        val rig = Rig(say("こんにちは"))
        assertEquals(TurnEnd.Completed("こんにちは", false), rig.run(this).end)
        assertEquals(rig.store.end, TurnEnd.Completed("こんにちは", false))
        assertEquals(1, rig.context.committed)
        assertTrue(rig.context.discarded == 0)
    }

    @Test fun 返答の先頭の空行は捨てる() = runTest {
        val events = Rig(say("\n\n答え\n\n続き")).run(this)
        assertEquals(TurnEnd.Completed("答え\n\n続き", false), events.end)
        assertEquals("答え\n\n続き", events.filterIsInstance<TurnEvent.TextDelta>().joinToString("") { it.text })
    }

    @Test fun ツールの結果をまとめて1回で返す() = runTest {
        val rig = Rig(Reply("調べます", listOf(search("a"), search("b"))), say("答え"))
        val events = rig.run(this)
        assertEquals(TurnEnd.Completed("答え", false), events.end)
        assertEquals(2, rig.context.inputs.size)
        assertEquals(2, rig.context.results(1).size)
        assertEquals(listOf("調べます"), rig.store.callTexts)
        assertEquals(listOf(ToolState.Running, ToolState.Done), rig.store.tools[0].history)
        assertEquals(listOf(1, 2), events.filterIsInstance<TurnEvent.TextDelta>().map { it.step })
    }

    @Test fun 操作の後の返答が空でも失敗とはしない() = runTest {
        val rig = Rig(use(ADD), Reply())
        assertEquals(TurnEnd.Completed("", false), rig.run(this).end)
        assertEquals(1, rig.context.committed)
    }

    @Test fun 呼ばずに操作したと答えたら1度だけ言い直させる() = runTest {
        val rig = Rig(say("予定を追加しました。"), use(ADD), say("予定を追加しました。"))
        val events = rig.run(this)
        assertEquals(TurnEnd.Completed("予定を追加しました。", false), events.end)
        assertEquals(listOf(TurnEvent.Withdrawn(1)), events.filterIsInstance<TurnEvent.Withdrawn>())
        assertEquals(ModelInput.User(Claims.nudge("依頼")), rig.context.inputs[1])
        assertEquals(1, rig.add.ran.size)

        val stubborn = Rig(say("予定を追加しました。"), say("予定を追加しました。"), say("来ない"))
        assertEquals(failed(FailReason.NotActed, "予定を追加しました。"), stubborn.run(this).end)
        assertEquals(1, stubborn.context.discarded)

        // 読んだだけで、追加したと答えた
        val read = Rig(use(SEARCH), say("予定を追加しました。"), use(ADD), say("できました"))
        assertIs<TurnEnd.Completed>(read.run(this).end)
        assertEquals(1, read.add.ran.size)
    }

    @Test fun 済んでいない操作を済んだと答えたら1度だけ言い直させる() = runTest {
        // 読み取りと一緒に頼まれたときは、読んだ結果を答えさせるので、モデルに続きを書かせる
        val both = Reply(calls = listOf(search("a"), ADD))
        val rig = Rig(both, say("予定を登録しました。"), say("許可されなかったため、追加していません。")).apply { approve = { false } }
        val events = rig.run(this)
        assertEquals(TurnEnd.Completed("許可されなかったため、追加していません。", false), events.end)
        assertEquals(listOf(TurnEvent.Withdrawn(2)), events.filterIsInstance<TurnEvent.Withdrawn>())
        assertEquals(ModelInput.User(Claims.CORRECTION), rig.context.inputs[2])
        assertTrue(rig.add.ran.isEmpty())

        val stubborn = Rig(both, say("予定を登録しました。"), say("予定を登録しました。"), say("来ない")).apply { approve = { false } }
        assertEquals(failed(FailReason.NotActed, "予定を登録しました。"), stubborn.run(this).end)
        assertEquals(1, stubborn.context.discarded)

        // 正しく断りを伝えた返答と、本当に済んだ操作は、そのまま通す
        val honest = Rig(both, say("許可されなかったため、登録しませんでした。")).apply { approve = { false } }
        assertTrue(honest.run(this).none { it is TurnEvent.Withdrawn })
        assertTrue(Rig(use(ADD), say("予定を登録しました。")).run(this).none { it is TurnEvent.Withdrawn })
    }

    @Test fun 操作したという返答の見分け() {
        val names = InitialTools.all.map { it.name }
        fun hit(user: String, reply: String, wrote: Boolean = false, called: Boolean = false) = Claims.unbacked(user, reply, names, wrote, called)
        for ((u, r) in listOf(
            "面談の予定を追加して" to "2027年1月18日の14:00から15:00に面談の予定を追加しました。", "鍵は棚の上とメモして" to "メモしました。",
            "玄関とメモに残しておいて" to "メモを保存します。タイトルは「Wi-Fiの置き場所」です。", "予定に入れておいて" to "入れておきました。",
            "鍵はどこ" to "search_notes{query:鍵}", "追加して" to "add_event(title=\"面談\")", "1月10日は空いてる？" to "カレンダーを確認します。1月10日の予定は空いています。", "10分のタイマー" to "10分のタイマーを設定しました。",
        )) assertTrue(hit(u, r), r)
        for ((u, r) in listOf(
            "こんにちは" to "こんにちは。", "合宿のメモを見せて" to "どのメモを見たいですか？", "予定が心配" to "カレンダーを確認しますか？", "予定を入れたい" to "何時に追加しますか？", "予定を追加して" to "予定を追加できませんでした。",
            "さっき何をメモした？" to "鍵の場所をメモしました。", "散歩のコツは" to "目標を設定します。", "add_event とは" to "add_event は予定を追加するツールです。",
            "タイマーの使い方を詳しく" to "まず時間を設定します。" + "あ".repeat(200),
        )) assertTrue(!hit(u, r), r)
        assertTrue(!hit("予定を追加して", "予定を追加しました。", wrote = true, called = true))
        assertTrue(!hit("1月10日は空いてる？", "その日に予定はありません。", called = true))
    }

    @Test fun 文章で届いた呼び出しも検査と承認を通す() = runTest {
        val written = "add_event{date:<|\"|>2027-01-18<|\"|>,end:<|\"|>15:00<|\"|>,start:<|\"|>14:00<|\"|>,title:<|\"|>面談<|\"|>}"
        val rig = Rig(say(written), say("追加しました"))
        val events = rig.run(this)
        assertEquals(TurnEnd.Completed("追加しました", false), events.end)
        assertEquals(1, rig.asked.size)
        assertEquals(1, rig.add.ran.size)
        assertEquals(listOf(""), rig.store.callTexts)
        assertTrue(TurnEvent.Withdrawn(1) in events)

        val names = InitialTools.all.map { it.name }
        assertEquals("""{"minutes":3}""", Claims.salvage("set_timer{minutes:3}", names)?.args.toString())
        for (bad in listOf("rm{a:1}", "set_timer{minutes:3} を実行", "set_timer(minutes=3)", "set_timer{minutes:3,minutes:4}", "set_timer{minutes:x}", "こんにちは"))
            assertEquals(null, Claims.salvage(bad, names), bad)
    }

    // --- 上限 ---

    @Test fun モデルを呼ぶ回数の上限() = runTest {
        val rig = Rig(use(search("a")), use(search("b")), use(search("c")), use(search("d")))
        assertEquals(failed(FailReason.CallLimit), rig.run(this).end)
        assertEquals(3, rig.search.ran.size)
        assertEquals(ToolState.Rejected, rig.store.states.last())
    }

    @Test fun E2Bは6回まで() = runTest {
        val rig = Rig(*Array(6) { use(search("$it")) }, limits = Limits.GemmaE2B)
        assertEquals(failed(FailReason.CallLimit), rig.run(this).end)
        assertEquals(6, rig.context.inputs.size)
    }

    @Test fun 一度に呼べるのは3件まで() = runTest {
        val rig = Rig(use(search("a"), search("b"), search("c"), search("d")), say("答え"))
        rig.run(this)
        assertEquals(3, rig.search.ran.size)
        assertEquals(4, rig.context.results(1).size)
        assertContains(rig.context.results(1)[3].json, "3件まで")
    }

    @Test fun 生成の上限で切れた文章と呼び出し() = runTest {
        assertEquals(TurnEnd.Completed("途中", true), Rig(Reply("途中", stop = StopReason.OutputLimit)).run(this).end)
        val rig = Rig(Reply(calls = listOf(ADD), stop = StopReason.OutputLimit))
        assertEquals(failed(FailReason.TruncatedCall), rig.run(this).end)
        assertTrue(rig.add.ran.isEmpty() && rig.asked.isEmpty())
    }

    @Test fun 同じ呼び出しは2回目に前の結果を返し3回目で終える() = runTest {
        val rig = Rig(use(SEARCH), use(SEARCH), use(SEARCH), say("来ない"))
        assertEquals(failed(FailReason.RepeatedCall), rig.run(this).end)
        assertEquals(1, rig.search.ran.size)
        assertEquals(rig.context.results(1), rig.context.results(2))
    }

    @Test fun 同じ返答の中の同じ書き込みは1回だけ() = runTest {
        val rig = Rig(use(ADD, ADD), say("追加しました"))
        rig.run(this)
        assertEquals(1, rig.add.ran.size)
        assertEquals(1, rig.asked.size)
    }

    @Test fun 書き込みの後は同じ読み取りをやり直す() = runTest {
        val rig = Rig(use(SEARCH), use(ADD), use(SEARCH), say("答え"))
        rig.run(this)
        assertEquals(2, rig.search.ran.size)
    }

    @Test fun ツール1件の時間切れ() = runTest {
        val rig = Rig(use(SEARCH), say("答え"), search = FakeTool(InitialTools.searchNotes) { awaitCancellation() })
        assertIs<TurnEnd.Completed>(rig.run(this).end)
        assertEquals(10_000, currentTime)
        assertEquals(listOf(ToolState.Failed), rig.store.states)
    }

    @Test fun 書き込みの時間切れと異常は不明とし自動でやり直さない() = runTest {
        for (run in listOf<suspend (ToolArgs) -> ToolResult>({ awaitCancellation() }, { error("x") }, { withTimeout(1.seconds) { awaitCancellation() } }, { throw CancellationException("x") })) {
            val rig = Rig(use(ADD), use(ADD), say("確認してください"), add = FakeTool(InitialTools.addEvent, Risk.Confirm, run))
            assertIs<TurnEnd.Completed>(rig.run(this).end)
            assertEquals(1, rig.add.ran.size)
            assertEquals(ToolState.Unknown, rig.store.states.first())
            assertContains(rig.context.results(1)[0].json, "実行済みかもしれない")
        }
    }

    @Test fun 依頼全体の時間切れ() = runTest {
        val rig = Rig(Reply("途中", hang = true))
        assertEquals(cancelled(CancelReason.TimeLimit, "途中"), rig.run(this).end)
        assertEquals(300_000, currentTime)
        assertEquals(1, rig.context.discarded)
    }

    @Test fun 持ち時間は生成とツールの合計で数える() = runTest {
        val slow = FakeTool(InitialTools.searchNotes) { delay(5.seconds); ToolResult.Ok(JsonPrimitive("a")) }
        val rig = Rig(Reply(calls = listOf(SEARCH), takes = 200.seconds), Reply(hang = true), search = slow)
        assertEquals(cancelled(CancelReason.TimeLimit), rig.run(this).end)
        assertEquals(300_000, currentTime)
    }

    @Test fun 承認待ちと一時停止は持ち時間に含めない() = runTest {
        val rig = Rig(Reply(calls = listOf(ADD), takes = 200.seconds), Reply("済み", takes = 90.seconds))
        rig.approve = { delay(4.minutes); rig.load.value = LoadLevel.Pause; true }
        launch { delay(20.minutes); rig.load.value = LoadLevel.Normal }
        val events = rig.run(this)
        assertEquals(TurnEnd.Completed("済み", false), events.end)
        assertTrue(TurnEvent.State(TurnState.Paused) in events)
    }

    // --- 検査と承認 ---

    @Test fun 却下の理由を返して直させる() = runTest {
        val rig = Rig(use(call("add_event", """{"title":"a"}""")), use(ADD), say("追加しました"))
        assertIs<TurnEnd.Completed>(rig.run(this).end)
        assertContains(rig.context.results(1)[0].json, "date, start, end")
        assertEquals(1, rig.add.ran.size)
    }

    @Test fun 形の崩れが2回続いたら終える() = runTest {
        val bad = RawToolCall("search_notes", null)
        val rig = Rig(use(bad), use(bad, ADD), say("来ない"))
        assertEquals(failed(FailReason.MalformedCall), rig.run(this).end)
        assertTrue(rig.asked.isEmpty())
        // 間に正しい呼び出しが入れば、数え直す
        assertIs<TurnEnd.Completed>(Rig(use(bad), use(SEARCH), use(bad), say("答え")).run(this).end)
    }

    @Test fun 承認するまで実行せず実行前に記録する() = runTest {
        val rig = Rig(use(ADD), say("追加しました"))
        rig.approve = { assertTrue(rig.add.ran.isEmpty()); assertEquals(ToolState.Waiting, rig.store.tools[0].state); true }
        rig.run(this)
        assertEquals(listOf(ToolState.Waiting, ToolState.Running, ToolState.Done), rig.store.tools[0].history)
        assertEquals("add_event ${rig.add.ran[0]}", rig.asked[0].preview)
    }

    @Test fun 拒否した操作は実行も再確認もしない() = runTest {
        val rig = Rig(Reply(calls = listOf(search("a"), ADD)), use(ADD), say("やめました"))
        rig.approve = { false }
        assertIs<TurnEnd.Completed>(rig.run(this).end)
        assertTrue(rig.add.ran.isEmpty())
        assertEquals(1, rig.asked.size)
        assertEquals(listOf(ToolState.Done, ToolState.Denied, ToolState.Rejected), rig.store.states)
    }

    @Test fun 断られただけならモデルに聞かず決まった文で終える() = runTest {
        val rig = Rig(use(ADD), say("来ない")).apply { approve = { false } }
        val events = rig.run(this)
        val said = "許可されなかったため、実行していません。"
        assertEquals(TurnEnd.Completed(said, false), events.end)
        assertEquals(TurnEvent.TextDelta(2, said), events.filterIsInstance<TurnEvent.TextDelta>().last())
        assertEquals(1, rig.context.inputs.size)
        assertEquals(events.end, rig.store.end)
        // 会話状態には、この結果が入っていない
        assertEquals(0 to 1, rig.context.committed to rig.context.discarded)
    }

    @Test fun 引数が変われば改めて承認を求める() = runTest {
        val other = call("add_event", """{"title":"歯医者","date":"2027-01-16","start":"10:00","end":"11:00"}""")
        val rig = Rig(use(ADD), use(other), say("追加しました"))
        rig.run(this)
        assertEquals(2, rig.asked.size)
    }

    @Test fun 承認は5分で取り消す() = runTest {
        val rig = Rig(use(ADD), say("来ない"))
        rig.approve = { awaitCancellation() }
        assertEquals(TurnEnd.Completed("許可を待つ時間が過ぎたため、実行していません。", false), rig.run(this).end)
        assertEquals(300_000, currentTime)
        assertTrue(rig.add.ran.isEmpty())
        assertEquals(listOf(ToolState.Denied), rig.store.states)
    }

    @Test fun 承認中に使えなくなったら実行しない() = runTest {
        val rig = Rig(use(ADD), say("できません"))
        rig.approve = { rig.blocked = "無効です。"; true }
        rig.run(this)
        assertTrue(rig.add.ran.isEmpty())
        assertEquals(listOf(ToolState.Rejected), rig.store.states)
    }

    @Test fun 権限がなければ1度だけ求めて得られたら続ける() = runTest {
        val rig = Rig(use(ADD), say("追加しました"))
        var asked = 0
        rig.blocked = "許可がありません。"
        rig.obtain = { asked++; rig.blocked = null }
        val events = rig.run(this)
        assertEquals(1, asked)
        assertTrue(TurnEvent.State(TurnState.AwaitingPermission("add_event")) in events)
        assertEquals(1, rig.asked.size)
        assertEquals(1, rig.add.ran.size)
    }

    @Test fun 権限が得られなければ理由をモデルに返す() = runTest {
        val rig = Rig(use(ADD), say("できません"))
        rig.blocked = "許可がありません。"
        rig.run(this)
        assertTrue(rig.add.ran.isEmpty() && rig.asked.isEmpty())
        assertContains(rig.context.results(1).single().json, "許可がありません")
    }

    // --- 中断 ---

    @Test fun 生成中の中断は会話状態を捨てる() = runTest {
        val rig = Rig(Reply("途中", hang = true))
        cancelAfter(rig, shortly)
        assertEquals(cancelled(CancelReason.User, "途中"), rig.store.end)
        assertEquals(1, rig.context.discarded)
        assertEquals(0, rig.context.committed)
    }

    @Test fun 書き込み後の中断も実行済みと記録する() = runTest {
        val rig = Rig(use(ADD), Reply(hang = true))
        cancelAfter(rig, shortly)
        assertEquals(listOf(ToolState.Done), rig.store.states)
        assertEquals(1, rig.context.discarded)
    }

    @Test fun 実行中の中断は書き込みだけ不明とする() = runTest {
        val write = Rig(use(ADD), add = FakeTool(InitialTools.addEvent, Risk.Confirm) { awaitCancellation() })
        cancelAfter(write, shortly)
        assertEquals(listOf(ToolState.Unknown), write.store.states)
        assertEquals(1, write.context.discarded)
        val read = Rig(use(SEARCH), search = FakeTool(InitialTools.searchNotes) { awaitCancellation() })
        cancelAfter(read, shortly)
        assertEquals(listOf(ToolState.Failed), read.store.states)
    }

    @Test fun 承認待ちの中断は実行しない() = runTest {
        val rig = Rig(use(ADD))
        rig.approve = { awaitCancellation() }
        cancelAfter(rig, shortly)
        assertTrue(rig.add.ran.isEmpty())
        assertEquals(listOf(ToolState.Rejected), rig.store.states)
        assertEquals(1, rig.context.discarded)
    }

    @Test fun 処理中の別の依頼は断り中断後は受け付ける() = runTest {
        val rig = Rig(Reply(hang = true), say("次"))
        val loop = rig.loop(this)
        val job = launch { loop.run(1, "a").toList() }
        runCurrent()
        assertEquals(listOf<TurnEvent>(TurnEvent.Busy), loop.run(1, "b").toList())
        job.cancel(); job.join()
        assertEquals(TurnEnd.Completed("次", false), loop.run(1, "c").toList().end)
    }

    // --- 負荷 ---

    @Test fun 抑制中は生成を短くする() = runTest {
        val rig = Rig(say("a"))
        rig.load.value = LoadLevel.Reduced
        rig.run(this)
        assertEquals(listOf(256), rig.context.tokens)
    }

    @Test fun 休止中でも利用者が選べば続ける() = runTest {
        val rig = Rig(say("a"))
        rig.load.value = LoadLevel.Pause
        assertIs<TurnEnd.Completed>(rig.run(this, hot = true).end)
    }

    @Test fun 過熱したらどの状態でも止める() = runTest {
        for (approving in listOf(false, true)) {
            val rig = if (approving) Rig(use(ADD)) else Rig(Reply("途中", hang = true))
            rig.approve = { awaitCancellation() }
            launch { delay(1.seconds); rig.load.value = LoadLevel.Stop }
            assertEquals(cancelled(CancelReason.Overheat, if (approving) "" else "途中"), rig.run(this).end)
            assertTrue(rig.add.ran.isEmpty())
        }
    }

    // --- 異常 ---

    @Test fun 容量超過は圧縮して1回だけ送り直す() = runTest {
        val full = Reply(error = ModelException.ContextFull())
        val ok = Rig(full, say("答え"))
        assertIs<TurnEnd.Completed>(ok.run(this).end)
        assertEquals(1, ok.context.compactions)
        assertEquals(ok.context.inputs[0], ok.context.inputs[1])
        assertEquals(failed(FailReason.ContextFull), Rig(full, full, say("来ない")).run(this).end)
    }

    @Test fun 入らないと分かっていれば先に圧縮する() = runTest {
        val rig = Rig(say("答え"))
        rig.context.fits = false
        rig.run(this)
        assertEquals(1, rig.context.compactions)
        assertEquals(1, rig.context.inputs.size)
    }

    @Test fun 推論の異常() = runTest {
        val broken = listOf(
            Reply(error = ModelException.EngineBroken()), Reply(error = IllegalStateException("x")),
            Reply(error = CancellationException("Task cancelled")), Reply("途中", finish = false),
        )
        for (r in broken) {
            val rig = Rig(r)
            assertEquals(failed(FailReason.EngineBroken, r.text), rig.run(this).end)
            assertEquals(1, rig.context.discarded)
        }
        assertEquals(failed(FailReason.EmptyReply), Rig(Reply()).run(this).end)
        val begin = Rig(say("a")).apply { context.beginError = ModelException.EngineBroken() }
        assertEquals(failed(FailReason.EngineBroken), begin.run(this).end)
    }

    @Test fun 記録できなければ実行しない() = runTest {
        for (c in listOf(SEARCH, ADD)) {
            val rig = Rig(use(c), say("来ない"))
            rig.store.failRunning = true
            assertEquals(failed(FailReason.Internal), rig.run(this).end)
            assertTrue(rig.search.ran.isEmpty() && rig.add.ran.isEmpty())
        }
    }

    @Test fun 終わりを記録できなければ確定しない() = runTest {
        val rig = Rig(say("答え"))
        rig.store.failEnd = true
        assertEquals(failed(FailReason.Internal, "答え"), rig.run(this).end)
        assertEquals(0, rig.context.committed)
        val commit = Rig(say("答え")).apply { context.commitError = IllegalStateException("x") }
        assertIs<TurnEnd.Completed>(commit.run(this).end)
        assertEquals(1, commit.context.discarded)
    }
}

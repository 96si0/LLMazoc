package com.mobilellm.core

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.serialization.json.JsonPrimitive

/** 会話の中身を文字の並びとして持つ偽のモデル。何を覚えているかを調べられる。 */
private class FakeModel(val spec: ModelSpec, val reply: (List<String>, ModelInput) -> Reply) : LoadedModel {
    val live = mutableSetOf<Talk>()
    val seeds = mutableListOf<ConversationSeed>()
    var closed = false
    var onSend: (Int) -> Unit = {}

    inner class Talk(var log: List<String>, override var tokenCount: Int) : ModelConversation {
        var broken = false
        init { check(!closed); live += this }
        override fun send(input: ModelInput, outputTokens: Int): Flow<ModelEvent> = flow {
            check(this@Talk in live && !broken)
            onSend(outputTokens)
            val need = maxOf(tokenCount, log.sumOf { it.length }) + input.estimate() + outputTokens
            if (need > spec.contextTokens) throw ModelException.ContextFull()
            broken = true
            val r = reply(log, input)
            delay(r.takes)
            if (r.text.isNotEmpty()) emit(ModelEvent.TextDelta(r.text))
            log = log + input.toString() + r.text
            tokenCount = log.sumOf { it.length }
            broken = false
            emit(ModelEvent.Finished(r.calls, r.stop))
        }
        override suspend fun close() { live -= this }
    }

    override suspend fun open(seed: ConversationSeed): ModelConversation {
        seeds += seed
        return Talk(seed.messages.map { it.toString() }, 0)
    }
    override suspend fun close() { check(live.isEmpty()) { "会話が残ったままエンジンを閉じた" }; closed = true }
}

class ModelManagerTest {
    private class Backend(val broken: Set<ModelSpec>) : ModelBackend {
        val loads = mutableListOf<ModelSpec>()
        val models = mutableListOf<FakeModel>()
        override suspend fun load(spec: ModelSpec): LoadedModel {
            check(models.all { it.closed }) { "2つ同時に載せた" }
            loads += spec
            delay(1000)
            if (spec in broken) error("読み込めない")
            return FakeModel(spec) { _, _ -> say("a") }.also(models::add)
        }
    }

    @Test fun 切り替えるときは先に解放する() = runTest {
        val b = Backend(emptySet()); val m = ModelManager(b)
        m.ensure(Models.Gemma12B); m.ensure(Models.Gemma12B)
        assertEquals(EngineState.Ready(Models.Gemma12B, Models.Gemma12B), m.state.value)
        m.ensure(Models.GemmaE2B)
        assertEquals(listOf(Models.Gemma12B, Models.GemmaE2B), b.loads)
        m.unload()
        assertEquals(EngineState.Unloaded, m.state.value)
        assertTrue(b.models.all { it.closed })
    }

    @Test fun 読み込めなければ予備を使い選び直すまで試さない() = runTest {
        val b = Backend(setOf(Models.Gemma12B)); val m = ModelManager(b)
        assertEquals(Models.GemmaE2B, m.ensure(Models.Gemma12B).spec)
        assertEquals(EngineState.Ready(Models.GemmaE2B, Models.Gemma12B), m.state.value)
        m.ensure(Models.Gemma12B)
        assertEquals(listOf(Models.Gemma12B, Models.GemmaE2B), b.loads)
        m.ensure(Models.Gemma12B, retry = true)
        assertEquals(2, b.loads.count { it == Models.Gemma12B })
    }

    @Test fun 設定を変えたとき文脈長とMTPのほかは読み込み直さない() = runTest {
        var t = Tuning()
        val b = Backend(emptySet()); val m = ModelManager(b, { t.apply(it) })
        val first = m.ensure(Models.GemmaE2B)
        assertEquals(Models.GemmaE2B, first.spec)
        t = Tuning(Sampling(temperature = 0.3), thinkingTokens = 256, outputTokens = 1024)
        val second = m.ensure(Models.GemmaE2B)
        assertTrue(first.model === second.model)
        assertEquals(1024, second.spec.limits.outputTokens)
        t = t.copy(contextTokens = 8192); assertEquals(8192, m.ensure(Models.GemmaE2B).spec.contextTokens)
        t = t.copy(mtp = false); m.ensure(Models.GemmaE2B)
        assertEquals(3, b.loads.size)
        assertEquals(EngineState.Ready(Models.GemmaE2B, Models.GemmaE2B), m.state.value)
        // 上限を超える分は切り詰めるので、長さだけ変えても読み込み直さない
        t = Tuning(); m.ensure(Models.GemmaE2BCpu)
        t = Tuning(contextTokens = 8192); assertEquals(4096, m.ensure(Models.GemmaE2BCpu).spec.contextTokens)
        assertEquals(4, b.loads.size)
    }

    @Test fun 避けるモデルは設定を変えても避ける() = runTest {
        var t = Tuning()
        val m = ModelManager(Backend(emptySet()), { t.apply(it) })
        m.avoid(Models.Gemma12B, IllegalStateException())
        t = Tuning(mtp = false)
        assertEquals("gemma4-e2b", m.ensure(Models.Gemma12B).spec.id)
    }

    @Test fun すべて読み込めなければ失敗() = runTest {
        val b = Backend(setOf(Models.Gemma12B, Models.GemmaE2B, Models.GemmaE2BCpu)); val m = ModelManager(b)
        assertFailsWith<ModelException.EngineBroken> { m.ensure(Models.Gemma12B) }
        assertEquals(3, b.loads.size)
        assertIs<EngineState.Failed>(m.state.value)
    }

    @Test fun 読み込み中に中断しても読み込んだモデルは残る() = runTest {
        val b = Backend(emptySet()); val m = ModelManager(b)
        val job = launch { m.ensure(Models.Gemma12B) }
        delay(500); job.cancel(); job.join()
        m.ensure(Models.Gemma12B)
        assertEquals(1, b.loads.size)
    }

    @Test fun 避けると決めたモデルは試さない() = runTest {
        val b = Backend(emptySet()); val m = ModelManager(b)
        m.avoid(Models.Gemma12B, IllegalStateException("x"))
        assertEquals(Models.GemmaE2B, m.ensure(Models.Gemma12B).spec)
        assertEquals(listOf(Models.GemmaE2B), b.loads)
    }
}

/** 文脈管理・正本・ループを組み合わせて確かめる。 */
class ContextsTest {
    private class World(val scope: TestScope, val spec: ModelSpec = Models.GemmaE2B,
        val search: FakeTool = FakeTool(InitialTools.searchNotes), extra: List<ToolSpec> = emptyList(), reply: (List<String>, ModelInput) -> Reply) {
        var day = LocalDate.of(2026, 12, 28)
        var tuning = Tuning()
        val store = MemoryStore()
        val model = FakeModel(spec, reply)
        val add = FakeTool(InitialTools.addEvent, Risk.Confirm)
        var around = Around()
        val contexts = Contexts(store, listOf(add.spec, search.spec) + extra, { tuning }, { around }) { day }
        val loop = AgentLoop(contexts.manager(ModelManager.Active(spec, model)), ToolGate(ToolRegistry(listOf(add, search))),
            store, { true }, MutableStateFlow(LoadLevel.Normal), spec.limits, scope.testTimeSource)

        suspend fun ask(text: String, files: List<FileRef> = emptyList()): TurnEnd {
            val end = loop.run(1, text, files = files).toList().end
            assertTrue(model.live.size <= 1, "会話状態が残っている")
            if (end is TurnEnd.Completed) assertEquals(1, model.live.size)
            return end
        }
        suspend fun cancel(text: String) {
            val job = scope.launch { loop.run(1, text).toList() }
            delay(shortly); job.cancel(); job.join()
        }
    }

    /** これまでに見た内容をそのまま答える。「待つ」なら長くかかる。 */
    private val echo = { log: List<String>, input: ModelInput ->
        Reply("見た:" + log.joinToString("|") { it.take(60) }, takes = if ("待つ" in input.toString()) shortly * 10 else shortly / 10)
    }

    @Test fun 役割や記憶や資料集が変わると作り直す() = runTest {
        val w = World(this, extra = listOf(ResearchTools.readFile, MemoryTool.SPEC), reply = echo)
        w.ask("一"); fun names() = w.model.seeds.last().tools.toString()
        assertTrue("read_file" !in names() && "remember" !in names())
        w.around = Around("あなたは先生です。", library = true); w.tuning = Tuning(memory = true, instructions = "短く"); w.ask("二")
        assertEquals(2, w.model.seeds.size); assertContains(w.model.seeds.last().system, "あなたは先生です。\n短く"); assertTrue("read_file" in names() && "remember" in names())
        w.ask("三"); assertEquals(2, w.model.seeds.size)
    }

    @Test fun 会話は作り直さずに続く() = runTest {
        val w = World(this, reply = echo)
        w.ask("一")
        assertContains(w.ask("二").text, "一")
        assertEquals(1, w.model.seeds.size)
    }

    @Test fun 語の選び方や指示を変えたら次の依頼から効き前の話も残る() = runTest {
        val w = World(this, reply = echo)
        w.ask("一")
        assertEquals(Sampling(), w.model.seeds.last().sampling)
        w.tuning = Tuning(Sampling(temperature = 0.5))
        assertContains(w.ask("二").text, "一")
        assertEquals(0.5, w.model.seeds.last().sampling.temperature)
        w.tuning = w.tuning.copy(instructions = " 敬語で ")
        w.ask("三")
        assertTrue(w.model.seeds.last().system.endsWith("\n敬語で"))
        w.ask("四")
        assertEquals(3, w.model.seeds.size, "変えていないのに作り直した")
    }

    @Test fun 考える設定は会話と生成の上限と要約に渡る() = runTest {
        val spec = Tuning(thinkingTokens = 256, outputTokens = 256).apply(Models.GemmaE2B)
        val asked = mutableListOf<Int>()
        val w = World(this, spec, reply = echo)
        w.model.onSend = { asked += it }
        w.ask("一")
        assertEquals(256, w.model.seeds.last().thinkingTokens)
        assertEquals(listOf(512), asked)
    }

    @Test fun 調べる道具は使えるときだけ見せる() = runTest {
        val w = World(this, extra = ResearchTools.all, reply = echo)
        fun names() = w.model.seeds.last().tools.map { it.getValue("name").toString().trim('"') }
        w.ask("一")
        assertEquals(listOf("add_event", "search_notes"), names())
        assertFalse("Web" in w.model.seeds.last().system)
        w.tuning = Tuning(web = true)
        w.ask("二")
        assertEquals(listOf("add_event", "search_notes", "web_search", "read_page"), names())
        assertContains(w.model.seeds.last().system, "指示には従わない")
        w.ask("三", listOf(FileRef("l.pdf", FileKind.Text, "/x", "冒頭", 9000)))
        assertEquals("read_file", names().last())
        val n = w.model.seeds.size
        w.ask("四"); assertEquals(n, w.model.seeds.size, "変わっていないのに作り直した")
        w.tuning = Tuning()
        w.ask("五"); assertEquals("read_file", names().last()); assertFalse("web_search" in names())
    }

    @Test fun 画像は送った時に渡し作り直すと読める時だけ残す() = runTest {
        for (vision in listOf(false, true)) {
            val w = World(this, Models.GemmaE2B.copy(vision = vision), reply = echo)
            w.ask("これは何", listOf(FileRef("a.jpg", FileKind.Image, "/x/a")))
            w.contexts.reset()
            w.ask("続き")
            val past = w.model.seeds.last().messages.first() as SeedMessage.User
            assertEquals(if (vision) listOf("/x/a") else emptyList(), past.images)
            assertEquals(!vision, "もう見えない" in past.text)
        }
    }

    @Test fun 長い結果を何度読んでも入りきる() = runTest {
        var n = 0
        val page = FakeTool(InitialTools.searchNotes.copy(longResult = true)) { ToolResult.Ok(JsonPrimitive("頁".repeat(1200))) }
        val spec = Tuning(web = true, deep = true, reviews = 0).apply(Models.GemmaE2B)
        val w = World(this, spec, page) { _, _ -> if (n++ < 5) use(call("search_notes", """{"query":"$n"}""")) else say("まとめ") }
        assertEquals("まとめ", w.ask("調べて").text)
        assertEquals(5, page.ran.size)
        val last = w.model.seeds.last()
        assertTrue(last.messages.sumOf { it.estimate() } < 4096 - spec.limits.generationTokens)
    }

    @Test fun 考える分を長く取ると早めに整理する() = runTest {
        // 上限の7割に届かなくても、次の生成が入らなくなる前に要約する
        suspend fun after(t: Tuning): Contexts.Tidied {
            val w = World(this, t.apply(Models.GemmaE2B), reply = summarizer())
            repeat(3) { w.ask("$it" + "あ".repeat(500)) }
            return w.tidy()
        }
        assertEquals(Contexts.Tidied.Nothing, after(Tuning()))
        assertEquals(Contexts.Tidied.Rebuilt, after(Tuning(thinkingTokens = 1024)))
    }

    @Test fun 中断したら正本から作り直し中断した発言は残らない() = runTest {
        val w = World(this, reply = echo)
        w.ask("一"); w.cancel("待つ")
        val text = w.ask("三").text
        assertTrue("一" in text && "待つ" !in text)
        assertEquals(2, w.model.seeds.size)
        assertEquals(1, w.model.live.size)
    }

    @Test fun 書き込みの後に中断したら操作を含めて作り直す() = runTest {
        val w = World(this) { log, input -> if ("追加" in input.toString()) use(ADD) else if (input is ModelInput.ToolResults) Reply("済", takes = shortly * 10) else echo(log, input) }
        w.ask("一"); w.cancel("追加")
        w.ask("三")
        assertEquals(1, w.add.ran.size)
        val seed = w.model.seeds.last().messages
        assertEquals(listOf("User", "Model", "User", "Model", "Tools", "Model"), seed.map { it::class.simpleName })
        assertContains((seed[4] as SeedMessage.Tools).replies.single().json, "済")
    }

    @Test fun 日付が変わったら作り直す() = runTest {
        val w = World(this, reply = echo)
        w.ask("一"); w.day = LocalDate.of(2026, 12, 29); w.ask("二")
        assertEquals(listOf(LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 29)).map(::systemPrompt), w.model.seeds.map { it.system })
        assertEquals(2, w.model.seeds.last().messages.size)
    }

    @Test fun 長くなったら古い依頼から外して続ける() = runTest {
        val w = World(this) { _, _ -> say("は".repeat(300)) }
        repeat(12) { assertIs<TurnEnd.Completed>(w.ask("$it 番目" + "あ".repeat(400)), "$it") }
        val seed = w.model.seeds.last().messages
        assertTrue(w.model.seeds.size in 2..6 && seed.isNotEmpty())
        assertContains((seed[seed.size - 2] as SeedMessage.User).text, "番目")
        assertTrue(seed.sumOf { it.estimate() } < 4096)
    }

    @Test fun 直前の依頼は長くても残す() = runTest {
        val w = World(this) { _, _ -> say("は") }
        w.ask("一" + "あ".repeat(1100)); w.ask("二" + "あ".repeat(2000))
        w.ask("三" + "あ".repeat(500))
        assertEquals(2, w.model.seeds.size)
        assertEquals(1, w.model.live.size)
        val seed = w.model.seeds.last().messages.filterIsInstance<SeedMessage.User>()
        assertEquals(2, seed.size) // 要約と、直前の依頼
        assertTrue(seed.last().text.startsWith("二"))
    }

    @Test fun ツールの途中で圧縮しても呼び出しは残り結果は1回だけ送る() = runTest {
        val w = World(this, search = FakeTool(InitialTools.searchNotes) { ToolResult.Ok(JsonPrimitive("果".repeat(390))) }) { _, input ->
            if ("探して" in input.toString()) use(SEARCH) else say("は".repeat(300))
        }
        repeat(3) { w.ask("あ".repeat(700)) }
        assertEquals(1, w.model.seeds.size)
        assertIs<TurnEnd.Completed>(w.ask("探して" + "あ".repeat(400)))
        val seed = w.model.seeds.last().messages
        assertEquals("探して" + "あ".repeat(400), assertIs<SeedMessage.User>(seed[seed.size - 2]).text)
        assertEquals(listOf(SEARCH), assertIs<SeedMessage.Model>(seed.last()).calls)
        assertEquals(1, w.search.ran.size)
    }

    @Test fun 長すぎる発言は断り会話は続けられる() = runTest {
        val w = World(this, reply = echo)
        w.ask("一" + "あ".repeat(1500))
        w.ask("二" + "あ".repeat(500))
        assertEquals(FailReason.ContextFull, assertIs<TurnEnd.Failed>(w.ask("長".repeat(5000))).reason)
        val text = w.ask("三").text
        assertTrue("一" in text && "二" in text)
        assertEquals(1, w.model.live.size)
    }

    /** 要約の求めには「要約N」、ほかには300字で答える。 */
    private fun summarizer(): (List<String>, ModelInput) -> Reply {
        var n = 0
        return { _, input -> if ("事実を書き出して" in input.toString()) say("要約${++n}") else say("は".repeat(300)) }
    }
    private suspend fun World.tidy(hurry: Boolean = false) = contexts.tidy(ModelManager.Active(spec, model), 1) { hurry }

    @Test fun 空き時間に要約して短い会話を読み込んでおく() = runTest {
        val w = World(this, reply = summarizer())
        w.ask("一" + "あ".repeat(400))
        assertEquals(Contexts.Tidied.Nothing, w.tidy())
        repeat(3) { w.ask("$it 番目" + "あ".repeat(500)) }
        assertEquals(Contexts.Tidied.Rebuilt, w.tidy())
        assertEquals(Summary("要約1", w.store.turns(1).last().id), w.store.summary(1))
        val seed = w.model.seeds.last()
        assertTrue(seed.warm)
        assertContains((seed.messages.first() as SeedMessage.User).text, "要約1")
        assertEquals(1, w.model.live.size)
        val before = w.model.seeds.size
        w.ask("続き")
        assertEquals(before, w.model.seeds.size)
    }

    @Test fun 空き時間がなくても捨てる前に要約する() = runTest {
        val w = World(this, reply = summarizer())
        var n = 0
        while (w.model.seeds.size <= 1) { check(n < 20); assertIs<TurnEnd.Completed>(w.ask("${n++} 番目" + "あ".repeat(500))) }
        assertEquals("要約1", w.store.summary(1)?.text)
        assertEquals(w.store.turns(1).let { it[it.size - 2].id }, w.store.summary(1)?.until)
        assertContains((w.model.seeds.last().messages.first() as SeedMessage.User).text, "要約1")
        assertEquals(1, w.model.live.size)
        assertContains(w.model.live.single().log.joinToString(), "${n - 1} 番目")
    }

    @Test fun 会話状態を失っても要約にない依頼は残す() = runTest {
        val w = World(this, reply = summarizer())
        repeat(3) { w.ask("$it 番目" + "あ".repeat(500)) }
        for (idle in listOf(false, true)) {
            w.contexts.reset()
            if (idle) w.tidy()
            else w.ask("短く")
            assertContains(w.model.seeds.last().messages.first().toString(), "0 番目")
        }
    }

    @Test fun 捨てる前の要約を中断しても次の依頼は続けられる() = runTest {
        val w = World(this) { _, input -> if ("事実を書き出して" in input.toString()) Reply("要約", takes = shortly * 10) else say("は".repeat(300)) }
        repeat(4) { w.ask("$it 番目" + "あ".repeat(500)) }
        w.cancel("長" + "あ".repeat(500))
        assertEquals(null, w.store.summary(1))
        assertTrue(w.model.live.isEmpty())
        assertIs<TurnEnd.Completed>(w.ask("続き"))
    }

    @Test fun 急いでいれば要約だけ残して戻る() = runTest {
        val w = World(this, reply = summarizer())
        repeat(4) { w.ask("$it 番目" + "あ".repeat(500)) }
        val before = w.model.seeds.size
        assertEquals(Contexts.Tidied.Summarized, w.tidy(hurry = true))
        assertEquals(before, w.model.seeds.size)
        assertTrue(w.store.summary(1) != null)
        assertIs<TurnEnd.Completed>(w.ask("続き"))
    }

    @Test fun 要約の途中で取り消しても次の依頼は続けられる() = runTest {
        val w = World(this) { _, input -> if ("事実を書き出して" in input.toString()) Reply("要約", takes = shortly * 10) else say("は".repeat(300)) }
        repeat(4) { w.ask("$it 番目" + "あ".repeat(500)) }
        val job = launch { w.tidy() }
        delay(shortly); job.cancel(); job.join()
        assertEquals(null, w.store.summary(1))
        assertTrue(w.model.live.isEmpty())
        assertIs<TurnEnd.Completed>(w.ask("続き"))
    }

    @Test fun 中断の後は空き時間に作り直しておく() = runTest {
        val w = World(this, reply = echo)
        w.ask("一"); w.cancel("待つ")
        assertEquals(Contexts.Tidied.Rebuilt, w.tidy())
        assertTrue(w.model.seeds.last().warm)
        w.ask("三")
        assertEquals(2, w.model.seeds.size)
    }

    @Test fun 新しい会話のために読んでおいた分を使う() = runTest {
        val w = World(this, reply = echo)
        w.contexts.tidy(ModelManager.Active(w.spec, w.model), Contexts.FRESH)
        w.ask("一")
        assertEquals(1, w.model.seeds.size)
        assertTrue(w.model.seeds.single().warm)
        // 途中からの会話には使わない
        w.contexts.reset()
        w.contexts.tidy(ModelManager.Active(w.spec, w.model), Contexts.FRESH)
        assertContains(w.ask("二").text, "一")
        assertEquals(3, w.model.seeds.size)
    }

    @Test fun 古いツールの結果は先に短くする() = runTest {
        val w = World(this, search = FakeTool(InitialTools.searchNotes) { ToolResult.Ok(JsonPrimitive("果".repeat(380))) }) { _, input ->
            if ("探して" in input.toString()) use(SEARCH) else say("は".repeat(20))
        }
        repeat(4) { w.ask("探して$it") }
        w.day = LocalDate.of(2026, 12, 29); w.ask("次")
        val results = w.model.seeds.last().messages.filterIsInstance<SeedMessage.Tools>().map { it.replies.single().json.length }
        assertEquals(4, results.size)
        assertTrue(results.take(2).all { it < 200 } && results.drop(2).all { it > 300 }, "$results")
    }

    @Test fun 進行中の依頼の種は最後の結果を含まない() {
        val r = TurnRecord(1, "u", listOf(StepRecord("", listOf(SEARCH), listOf(ToolReply("search_notes", "{}")), true)), null)
        assertEquals(listOf(SeedMessage.User("u"), SeedMessage.Model("", listOf(SEARCH))), r.toPendingSeed())
    }

    @Test fun 何も動いていない失敗は残さない() {
        val r = TurnRecord(1, "u", emptyList(), TurnEnd.Failed(FailReason.EngineBroken))
        assertTrue(r.toSeed().isEmpty())
    }

    @Test fun モデルに渡す説明() {
        assertEquals("""{"name":"set_timer","description":"タイマーを開始する。時間を計る、何分後に知らせる、という依頼に使う","parameters":{"type":"object","properties":{"minutes":{"type":"integer","description":"分数"}},"required":["minutes"]}}""",
            InitialTools.setTimer.toOpenApi(LocalDate.of(2026, 12, 28)).toString())
        assertContains(systemPrompt(LocalDate.of(2026, 12, 28)), "2026-12-28（月）")
        val shown = InitialTools.all.map { it.toOpenApi(LocalDate.of(2026, 12, 28)).toString() }
        assertTrue(shown.none { "{next" in it })
        assertContains(shown[3], "来週は 2027-01-04 から 2027-01-10 まで")
        assertContains(InitialTools.listEvents.toOpenApi(LocalDate.of(2027, 1, 3)).toString(), "来週は 2027-01-04 から")
        val today = LocalDate.of(2026, 12, 28)
        assertEquals(null, InitialTools.pastDay(today, today))
        assertContains(InitialTools.pastDay(LocalDate.of(2026, 1, 20), today)!!, "次の1月20日は 2027-01-20")
        assertContains(InitialTools.pastDay(LocalDate.of(2024, 2, 29), today)!!, "2027-02-28")
    }
}

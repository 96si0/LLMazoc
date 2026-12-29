package com.mobilellm.app

import android.content.Intent
import com.mobilellm.core.AgentLoop
import com.mobilellm.core.ConversationStore
import com.mobilellm.core.Memory
import com.mobilellm.core.libraryHint
import com.mobilellm.core.Contexts
import com.mobilellm.core.EngineState
import com.mobilellm.core.FailReason
import com.mobilellm.core.FileKind
import com.mobilellm.core.FileRef
import com.mobilellm.core.IMAGE_TOKENS
import com.mobilellm.core.estimateTokens
import com.mobilellm.core.hintFrom
import com.mobilellm.core.LoadLevel
import com.mobilellm.core.ModelException
import com.mobilellm.core.ModelManager
import com.mobilellm.core.ModelSpec
import com.mobilellm.core.Models
import com.mobilellm.core.TurnEnd
import com.mobilellm.core.TurnEvent
import com.mobilellm.core.TurnState
import com.mobilellm.core.Tuning
import com.mobilellm.data.Assistant
import com.mobilellm.data.ChatStore
import com.mobilellm.data.Collection
import com.mobilellm.data.ShownTurn
import com.mobilellm.data.ToolRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 画面の1行。[turn] があれば、済んだ依頼の後に出す操作の行。[tool] があれば、モデルの文章ではなく実際の実行記録。[thought] があれば、答える前に考えた内容。 */
data class Line(val fromUser: Boolean, val text: String, val end: TurnEnd? = null, val tool: ToolRow? = null, val files: List<FileRef> = emptyList(), val thought: String? = null, val turn: ShownTurn? = null) {
    /** モデルの返答の文章か。 */
    val spoken get() = !fromUser && tool == null && thought == null && turn == null
}

/** [busySince] は、待ち始めた時刻。待っている間は経過秒を画面に出す。[draft] は、入力欄に戻す文。 [stopping] は、中断を押した時刻。 */
data class ChatState(
    val conversation: Long? = null,
    val lines: List<Line> = emptyList(),
    val wanted: ModelSpec = Models.Gemma12B,
    val turn: TurnState? = null,
    val busySince: Long? = null,
    val stopping: Long? = null,
    val tidying: Boolean = false,
    val notice: String? = null,
    val draft: String? = null,
    /** 次の発言に添えるファイル。 */
    val attached: List<FileRef> = emptyList(),
    val attaching: Boolean = false,
    val assistant: Assistant? = null,
    val collection: Collection? = null,
    /** 残さない会話か。 */
    val temporary: Boolean = false,
    /** 書き直して送ろうとしている依頼。 */
    val editing: Long? = null,
    /** 返答が終わったら送る発言。 */
    val queued: String? = null,
    /** 送られた依頼に答えている途中か。次に送る発言を待たせている間も含む。 */
    val answering: Boolean = false,
)

/** 画面と部品の間に立ち、1回に1つの仕事だけを進める。すべてメインスレッドで呼ぶ。 */
class ChatController(
    private val app: HarnessApp,
    private val contexts: Contexts,
    private val loop: (ModelManager.Active, ConversationStore) -> AgentLoop,
) {
    private val models = app.models
    private val settings = app.settings
    private val store = app.store
    private val scope = app.scope
    private var job: Job? = null

    /** 返答を終えた後の、要約と作り直し。次の仕事は、これが区切れるのを待つ。 */
    private var idle: Job? = null
    private var hurry = false
    private val _state = MutableStateFlow(ChatState(wanted = settings.wanted))
    val state: StateFlow<ChatState> = _state.asStateFlow()

    init {
        // 前回、読み込みの途中でアプリごと落ちていたら、同じモデルを自動では試さない
        settings.loading?.let { id ->
            settings.loading = null
            if (settings.tuning.contextTokens > Tuning().contextTokens) {
                settings.tuning = settings.tuning.copy(contextTokens = Tuning().contextTokens)
                _state.update { it.copy(notice = "前回、モデルの読み込み中にアプリが終了したため、context_length を標準に戻しました。") }
            }
            val spec = app.registry.spec(id)
            if (spec != null) {
                scope.launch { models.avoid(spec, IllegalStateException("前回の読み込み中に終了した")) }
                val next = Models.fallback(spec)
                if (next != null && spec.id != Models.GemmaE2B.id) _state.update { it.copy(notice = "前回、${spec.label} の読み込み中にアプリが終了したため、${next.label} を使います。${spec.label} を試すには、もう一度選んでください。") }
                else if (next == null) _state.update { it.copy(notice = "前回、${spec.label} の読み込み中にアプリが終了しました。別のモデルを選んでください。もう一度選ぶと、また試します。") }
            }
        }
        start {
            store.forgetTemporary()
            if (store.recover() > 0) _state.update { it.copy(notice = "前回は、返答の途中でアプリが終了しました。") }
            val last = settings.conversation?.takeIf { id -> store.conversations().any { it.id == id } }
            show(last)
            settings.draft?.let { d -> _state.update { it.copy(draft = d) } }
            sweep()
        }
        scope.launch { models.state.collect { s -> settings.loading = (s as? EngineState.Loading)?.spec?.id } }
    }

    /** [load] が false なら、使うときまで読み込まない。 */
    fun choose(spec: ModelSpec, load: Boolean = true) = start {
        _state.update { it.copy(wanted = spec, notice = null) }
        settings.wanted = spec
        if (load) ready(retry = true)?.let(::prepare)
    }

    /** 加えたモデルの設定が変わったら、選んでいるものにも反映する。 */
    fun renewModel() { val spec = settings.wanted; if (spec != _state.value.wanted) choose(spec, models.state.value is EngineState.Ready) }

    /** [id] が null なら、新しい会話を始める。 */
    fun open(id: Long?) = start {
        show(id)
        _state.update { it.copy(notice = null) }
        if (models.state.value is EngineState.Ready) ready(retry = false)?.let(::prepare)
    }

    /** まだ始まっていない会話なら次の発言から、始まっていればこの会話のこれからの返答に使う。 */
    fun assign(assistant: Assistant?, collection: Collection?) = start {
        _state.value.conversation?.let { store.assign(it, assistant?.id, collection?.id) }
        _state.update { it.copy(assistant = assistant, collection = collection) }
    }

    /** 相手を選ぶ。相手に決めてあれば、モデル、Web、じっくり、資料集も合わせる。 */
    fun meet(a: Assistant?) = start {
        val t = settings.tuning
        if (a != null) settings.tuning = t.copy(web = (a.web ?: t.web) && (a.web != true || settings.explainedWeb), deep = a.deep ?: t.deep)
        val shelf = if (a == null) _state.value.collection else a.collection?.let { id -> app.library.collections().firstOrNull { it.id == id } }
        val spec = app.registry.spec(a?.model) ?: _state.value.wanted
        settings.wanted = spec
        _state.value.conversation?.let { store.assign(it, a?.id, shelf?.id) }
        _state.update { it.copy(assistant = a, collection = shelf, wanted = spec, notice = null) }
        if (models.state.value is EngineState.Ready) ready(retry = false)?.let(::prepare)
    }

    /** ライブラリで直した内容を、開いている会話に反映する。 */
    suspend fun refresh() {
        val s = _state.value
        val a = s.assistant?.let { app.library.assistant(it.id) }
        val c = s.collection?.let { c -> app.library.collections().firstOrNull { it.id == c.id } }
        _state.update { it.copy(assistant = a, collection = c) }
    }

    /** 残さない会話にするか。始まる前だけ選べる。 */
    fun setTemporary(on: Boolean) { if (_state.value.conversation == null) _state.update { it.copy(temporary = on) } }

    /** 残さない会話を、残すことにする。 */
    fun keep() = start { _state.value.conversation?.let { store.keep(it); settings.conversation = it }; _state.update { it.copy(temporary = false) } }

    /** 同じ所から枝分かれした、別の返答に移る。 */
    fun select(turn: Long) = start { _state.value.conversation?.let { id -> contexts.reset(); store.select(id, turn); show(id) } }

    /** 最初から [turn] までを新しい会話に写し、そちらを開く。 */
    fun fork(turn: Long) = start {
        _state.value.conversation?.let { id -> contexts.reset(); show(store.fork(id, turn)); _state.update { it.copy(notice = "ここまでの内容を写して、新しい会話を作りました。元の会話は残っています。") } }
    }

    fun edit(turn: ShownTurn?) = _state.update { it.copy(editing = turn?.id, attached = turn?.files.orEmpty(), draft = turn?.user) }

    fun queue(text: String?) = _state.update { it.copy(queued = text?.trim()?.ifEmpty { null }) }
    fun notice(text: String) = _state.update { it.copy(notice = text) }

    /** 返答が終わった後、待たせていた発言を送る。うまく終わっていなければ、入力欄に戻す。 */
    private fun dequeue() = scope.launch {
        job?.join()
        if (_state.value.queued == null) return@launch
        val text = _state.value.queued ?: return@launch
        val last = _state.value.lines.lastOrNull { it.turn == null }?.end
        val go = last is TurnEnd.Completed && app.monitor.load.value <= LoadLevel.Reduced && _state.value.busySince == null
        // answering は、次を始めるまで消さない。間が空くと、背後で動かすサービスが終わってしまう
        _state.update { it.copy(queued = null) }
        if (!go || !send(text, files = emptyList())) _state.update { it.copy(draft = text, answering = false) }
    }

    /** 通知から届いた発言。読み込みや整理の途中なら終わりを待ち、返答の途中ならその次に送る。 */
    fun receive(text: String) {
        if (_state.value.answering) return queue(listOfNotNull(_state.value.queued, text).joinToString("\n"))
        _state.update { it.copy(answering = true) }
        scope.launch {
            while (job?.isCompleted == false) job?.join()
            if (!send(text, files = emptyList(), replace = null)) _state.update { it.copy(draft = text, answering = false) }
        }
    }

    fun delete(id: Long): Job? = if (start {
            store.deleteConversation(id)
            sweep()
            contexts.reset()
            if (_state.value.conversation == id) show(null)
        }) job else null

    /** 始められなければ false。[allowWhileHot] は、端末を休ませる段階だと知ったうえで、利用者が続行を選んだとき true にする。 */
    fun send(text: String, allowWhileHot: Boolean = false, files: List<FileRef> = _state.value.attached, replace: Long? = _state.value.editing, with: ModelSpec? = null): Boolean {
        val body = text.trim().ifEmpty { if (files.isEmpty()) return false else if (files.any { it.kind == FileKind.Image }) "この画像について説明してください。" else "この文書の要点をまとめてください。" }
        if (_state.value.attaching) return false
        val started = start(answering = true) {
            val before = _state.value.lines
            val last = before.lastOrNull()?.turn?.id
            // 書き直すところから先は、別の枝になる
            val above = if (replace == null) before else before.take(before.indexOfFirst { it.turn?.id == replace }.let { at -> before.take(maxOf(at, 0)).indexOfLast { it.turn != null } + 1 })
            _state.update { it.copy(lines = above + Line(true, body, files = files), notice = null, draft = null, attached = emptyList(), editing = null) }
            if (with != null) { settings.wanted = with; _state.update { it.copy(wanted = with) } }
            val private = _state.value.temporary
            if (!private) settings.draft = body
            var saved = false
            try {
                val active = ready(retry = false) ?: return@start
                if (!active.spec.vision && files.any { it.kind == FileKind.Image }) {
                    _state.update { it.copy(notice = if (active.spec.seesImages) "いまは CPU で動いているため、画像を読めません。画像を外して送ってください。" else "${active.spec.label} は、画像を読めません。画像を外すか、12B か E2B を選んで送ってください。") }
                    return@start
                }
                app.web.permit(body)
                val id = _state.value.conversation ?: _state.value.let { s -> store.createConversation(body, private, s.assistant?.id, s.collection?.id) }.also { id ->
                    if (!private) settings.conversation = id
                    _state.update { it.copy(conversation = id) }
                }
                val shelf = app.shelf(_state.value.collection?.id)
                val earlier = if (replace == null) store.files(id) else store.filesBefore(id, replace)
                val memories = if (app.tuning.memory) Memory.related(app.library.memories(), body) else ""
                val hint = memories + withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val room = app.resultChars() * 6 / 10
                    hintFrom(earlier + files, body, if (shelf.isEmpty()) room else room / 2) + libraryHint(shelf, body, room)
                }
                if (replace != null) contexts.reset() // 持っている会話状態は、元の枝のもの
                loop(active, store.writer(active.spec.id, if (replace == null) ChatStore.From.Head else ChatStore.From.Replace(replace))).run(id, body, allowWhileHot, files, hint).collect { event ->
                    if (!saved && event is TurnEvent.State && event.state != TurnState.Preparing) { saved = true; settings.draft = null }
                    show(event, active)
                }
                saved = true
                prepare(active)
            } finally {
                withContext(NonCancellable) {
                    // 記録に残ったものを出し直す。始まる前に終わったら、発言を入力欄に戻す
                    val id = _state.value.conversation
                    val turns = id?.let { store.shown(it) }.orEmpty()
                    if (saved || turns.lastOrNull()?.let { it.user == body && it.id != last } == true) {
                        settings.draft = null
                        _state.update { it.copy(lines = turns.flatMap(::lines)) }
                    } else _state.update { it.copy(lines = before, draft = body, attached = files, editing = replace) }
                }
            }
        }
        if (started) dequeue()
        if (started && app.visible.value) app.startForegroundService(Intent(app, TurnService::class.java))
        return started
    }

    /** 選ばれたファイルを読み取り、次の発言に添える。入りきらない分は断る。 */
    fun attach(uris: List<android.net.Uri>) {
        if (uris.isEmpty() || _state.value.attaching) return
        _state.update { it.copy(attaching = true, notice = null) }
        scope.launch {
            try {
                for (uri in uris) {
                    val room = room(_state.value.attached)
                    if (room < IMAGE_TOKENS) throw AttachException("これ以上は添付できません。いま添えたものを送ってから、続けてください。")
                    val new = app.attachments.import(uri, (room - 80).coerceAtMost(_state.value.wanted.context(app.tuning.contextTokens) / 4), (room / (IMAGE_TOKENS + 20)).coerceAtMost(3))
                    _state.update { it.copy(attached = it.attached + new) }
                }
            } catch (e: AttachException) {
                _state.update { it.copy(notice = e.message) }
            } finally {
                _state.update { it.copy(attaching = false) }
            }
        }
    }

    fun detach(file: FileRef) {
        _state.update { it.copy(attached = it.attached - file) }
        scope.launch { sweep() }
    }

    /** 添付にまだ使えるトークン数。指示とツールの説明、考える分と返答の分を先に除く。 */
    private fun room(files: List<FileRef>): Int {
        val spec = app.tuning.apply(_state.value.wanted)
        val all = (spec.contextTokens - spec.limits.generationTokens - RESERVED).coerceAtMost(spec.contextTokens / 2)
        return all - files.sumOf { if (it.kind == FileKind.Image) IMAGE_TOKENS + 20 else estimateTokens(it.excerpt) + 60 }
    }

    /** 会話にも入力欄にも残っていない添付を消す。 */
    private suspend fun sweep() = app.attachments.sweep { store.filePaths() + _state.value.attached.map { it.path } + _state.value.lines.flatMap { l -> l.files.map { it.path } } }

    fun stop() {
        if (job?.isActive != true) return
        _state.update { it.copy(stopping = it.stopping ?: System.currentTimeMillis()) }
        job?.cancel()
    }

    /** 使っていなければ、モデルを下ろす。 */
    fun releaseIfIdle(why: String): Job? = if (start { android.util.Log.i("Harness", "モデルを下ろす: $why"); contexts.reset(); models.unload() }) job else null

    fun releaseWhenIdle(why: String) = scope.launch { job?.join(); releaseIfIdle(why) }

    /** 会話画面を通さずにモデルを使う間、依頼の処理中と同じ扱いにする。使っている最中に下ろされるのを防ぐ。 */
    suspend fun occupy(block: suspend () -> Unit) = withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
        while (!start(block = block)) job?.join()
        job?.join()
    }

    /** 返答の作り方が変わったら、空いているうちに準備し直す。返答の途中なら、次の依頼のときに反映される。 */
    fun retune() = start { if (models.state.value is EngineState.Ready) ready(retry = true)?.let(::prepare) }

    /** ダウンロードが済んだら、時間のかかる最初の準備を済ませておく。 */
    fun installed(spec: ModelSpec) {
        if (spec == _state.value.wanted) start { ready(retry = true) }
    }

    /** モデルのファイルを消す前に呼ぶ。返答の途中なら false。 */
    suspend fun release(): Boolean {
        releaseIfIdle("ファイルを消す")?.join() ?: return false
        return true
    }

    /** 次の発言に備えて、空き時間に会話を整理し、読み込ませておく。 */
    private fun prepare(active: ModelManager.Active) {
        // 抑制の段階でも行う。省いても、次の依頼の途中で同じ仕事をすることになる
        if (app.monitor.load.value > LoadLevel.Reduced || !app.visible.value) return
        val id = _state.value.conversation ?: Contexts.FRESH
        idle = scope.launch {
            job?.join()
            _state.update { it.copy(tidying = true) }
            try {
                contexts.tidy(active, id) { hurry }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Harness", "会話の整理に失敗", e) // 次の依頼で正本から作り直す
                contexts.reset()
            } finally {
                _state.update { it.copy(tidying = false) }
            }
        }
    }

    /** 読み込めたら、使うモデルを返す。 */
    private suspend fun ready(retry: Boolean): ModelManager.Active? = try {
        models.ensure(_state.value.wanted, retry)
    } catch (e: ModelException) {
        _state.update { it.copy(notice = "${_state.value.wanted.label} を読み込めませんでした。「設定」の「モデル」で、ファイルがあるかを確かめてください。" + (if (_state.value.wanted.id.startsWith("own-")) "ファイルがあるなら、この端末では動かないモデルかもしれません。「設定」で動かす場所を変えられます。" else "") + "（${e.cause?.message ?: e.message}）") }
        null
    }

    private suspend fun show(id: Long?) {
        val info = id?.let { store.conversation(it) }
        settings.conversation = id.takeIf { info?.temporary != true }
        val lines = id?.let { store.shown(it) }.orEmpty().flatMap(::lines)
        val assistant = info?.assistant?.let { app.library.assistant(it) }
        val shelf = info?.collection?.let { c -> app.library.collections().firstOrNull { it.id == c } }
        _state.update { it.copy(conversation = id, lines = lines, assistant = assistant, collection = shelf, temporary = info?.temporary == true, editing = null) }
        if (store.forgetTemporary(except = id) > 0) sweep()
    }

    private fun lines(t: ShownTurn): List<Line> = buildList {
        add(Line(true, t.user, files = t.files))
        t.thought?.let { add(Line(false, "", thought = it)) }
        for ((text, tools) in t.steps) {
            if (text.isNotBlank()) add(Line(false, text))
            tools.forEach { add(Line(false, "", tool = it)) }
        }
        t.end?.let { add(Line(false, it.text, it)); add(Line(false, "", turn = t)) }
    }

    private var step = 0

    private suspend fun show(event: TurnEvent, active: ModelManager.Active) {
        when (event) {
            is TurnEvent.State -> _state.update { it.copy(turn = event.state) }
            is TurnEvent.TextDelta -> _state.update { s ->
                val last = s.lines.last()
                if (event.step == step && last.spoken) s.copy(lines = s.lines.dropLast(1) + last.copy(text = last.text + event.text))
                else s.copy(lines = s.lines + Line(false, event.text)).also { step = event.step }
            }
            is TurnEvent.Withdrawn -> _state.update { s ->
                val last = s.lines.last()
                if (event.step == step && last.spoken) s.copy(lines = s.lines.dropLast(1)) else s
            }
            is TurnEvent.ThoughtDelta -> _state.update { s ->
                val at = s.lines.indexOfLast { it.fromUser } + 1
                val old = s.lines.getOrNull(at)?.thought
                s.copy(lines = s.lines.take(at) + Line(false, "", thought = old.orEmpty() + event.text) + s.lines.drop(if (old == null) at else at + 1))
            }
            is TurnEvent.ToolRecord -> _state.update { it.copy(lines = it.lines + Line(false, "", tool = ToolRow(event.name, event.args, event.state, event.source))) }
            is TurnEvent.Generated -> runCatching {
                store.logGeneration(active.spec.id, event.stats, event.stop.name, event.firstMillis, event.totalMillis, app.monitor.last.headroom)
            }
            is TurnEvent.Problem -> android.util.Log.w("Harness", "依頼の処理中の異常", event.cause)
            is TurnEvent.Ended -> {
                // 壊れたエンジンを使い続けない。次の依頼で読み込み直す
                if ((event.end as? TurnEnd.Failed)?.reason == FailReason.EngineBroken) { contexts.reset(); models.unload() }
            }
            TurnEvent.Busy -> Unit
        }
    }

    private fun start(answering: Boolean = false, block: suspend () -> Unit): Boolean {
        if (job?.isCompleted == false) return false
        _state.update { it.copy(busySince = System.currentTimeMillis(), stopping = null, answering = answering || it.answering) }
        app.setWorking(true)
        job = scope.launch {
            try {
                hurry = true
                idle?.join()
                hurry = false
                block()
            } finally {
                hurry = false
                _state.update { it.copy(busySince = null, turn = null, stopping = null, answering = it.answering && it.queued != null) }
                app.setWorking(false)
            }
        }
        return true
    }

    private companion object {
        /** 指示とツールの説明、発言そのものに使う分の見積もり。 */
        const val RESERVED = 1100
    }
}

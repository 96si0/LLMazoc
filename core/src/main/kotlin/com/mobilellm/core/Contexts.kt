package com.mobilellm.core

import java.time.LocalDate
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

/** 会話ごとの事情。[persona] は指示文に足す役割や記憶、[library] は資料集を使えること。 */
data class Around(val persona: String = "", val library: Boolean = false)

/**
 * 会話状態を1つだけ保持し、依頼の間は貸し出す。
 * 依頼ごとに複製して元を残す方法は、12B で返答のたびに約15秒余計にかかったため採らない。
 * 代わりに、中断や失敗で途中まで進んだ会話状態は捨て、次の依頼で正本から作り直す。
 * 要約と作り直しには時間がかかるので、返答を終えた後の空き時間に [tidy] で済ませておく。
 */
class Contexts(
    private val history: HistorySource,
    private val tools: List<ToolSpec>,
    private val tuning: () -> Tuning = { Tuning() },
    /** 会話ごとに違う設定。まだ始まっていない会話なら [FRESH] で聞く。 */
    private val around: suspend (conversationId: Long) -> Around = { Around() },
    private val today: () -> LocalDate,
) {
    private class Held(val conversationId: Long, val model: LoadedModel, val system: String, val talk: Talk)

    /** 会話を作った後では変えられない設定。 */
    private data class Style(val sampling: Sampling, val thinkingTokens: Int, val tools: List<ToolSpec>)
    private fun style(active: ModelManager.Active, turns: List<TurnRecord>, around: Around) = Style(tuning().sampling, active.spec.limits.thinkingTokens, if (!active.spec.tools) emptyList() else tools.filter {
        when (it.only) {
            Only.Always -> true
            Only.Web -> tuning().web
            Only.LongFile -> around.library || turns.any { t -> t.files.any(FileRef::long) }
            Only.Memory -> tuning().memory
        }
    })
    private fun system(active: ModelManager.Active, around: Around) = systemPrompt(today(), listOf(around.persona, tuning().instructions).filter { it.isNotBlank() }.joinToString("\n"), tuning().web && active.spec.tools)

    /** [floor] は、まだ何も送っておらず実数が分からない間に使う見積もり。 */
    private class Talk(val conversation: ModelConversation, val floor: Int, val style: Style) {
        val tokens get() = conversation.tokenCount.takeIf { it > 0 } ?: floor
    }

    private val lock = Mutex()
    private var held: Held? = null

    /** モデルを解放する前や、会話を切り替えるときに呼ぶ。 */
    suspend fun reset() = lock.withLock { drop() }

    fun manager(active: ModelManager.Active): ContextManager = object : ContextManager {
        override suspend fun begin(conversationId: Long, turnId: Long): WorkingContext = lock.withLock {
            val around = around(conversationId)
            val now = system(active, around)
            // 日付が変わると指示も変わるので、作り直す
            val turns = history.turns(conversationId)
            val past = past(conversationId, turnId, turns)
            val style = style(active, turns, around)
            held?.let {
                val same = it.conversationId == conversationId || (it.conversationId == FRESH && past.turns.isEmpty())
                if (!same || it.model !== active.model || it.system != now || it.talk.style != style) drop()
            }
            withContext(NonCancellable) {
                val talk = held?.talk ?: open(active, now, past, emptyList(), 0, 0.5, style)
                held = null
                Working(active, conversationId, turnId, now, talk)
            }
        }
    }

    /**
     * 返答を終えた後の空き時間に呼ぶ。使用量が増えていれば、要約を作り、短くした会話を読み込ませておく。
     * 会話状態がなければ（中断の後など）、正本から作って読み込ませておく。まだ始まっていない会話には [FRESH] を渡す。
     * 次の発言が来たら [hurry] が true を返すようにする。要約を書き終えたところで、作り直さずに戻る。
     */
    suspend fun tidy(active: ModelManager.Active, conversationId: Long, hurry: () -> Boolean = { false }): Tidied = lock.withLock {
        val around = around(conversationId)
        val now = system(active, around)
        val turns = history.turns(conversationId)
        val style = style(active, turns, around)
        val h = held?.takeIf { it.conversationId == conversationId && it.model === active.model && it.system == now && it.talk.style == style }
        if (h == null) {
            drop()
            if (hurry()) return@withLock Tidied.Nothing
            val past = past(conversationId, Long.MAX_VALUE, turns)
            hold(conversationId, active, now, open(active, now, past, emptyList(), 0, 0.5, style, warm = true))
            return@withLock Tidied.Rebuilt
        }
        // 考える分や返答を長く取る設定では、次の発言が入る余地も早くなくなる
        val full = minOf((active.spec.contextTokens * TIDY_AT).toInt(), active.spec.contextTokens - active.spec.limits.generationTokens - NEXT_INPUT)
        if (h.talk.tokens < full) return@withLock Tidied.Nothing
        val until = turns.lastOrNull()?.id ?: return@withLock Tidied.Nothing
        var done = false
        try {
            summarize(h.talk, conversationId, until, active)
            done = true
        } finally {
            if (!done) drop()
        }
        if (hurry()) return@withLock Tidied.Summarized
        // 2つ同時に持つとメモリが増えるので、先に閉じる
        drop()
        hold(conversationId, active, now, open(active, now, past(conversationId, Long.MAX_VALUE, turns), emptyList(), 0, 0.5, style, warm = true))
        Tidied.Rebuilt
    }

    enum class Tidied { Nothing, Summarized, Rebuilt }

    private fun hold(conversationId: Long, active: ModelManager.Active, system: String, talk: Talk) {
        held = Held(conversationId, active.model, system, talk)
    }

    /** 済んだ依頼を古い順に並べたもの。[turns] は番号と中身。 */
    private class Past(val turns: List<Pair<Long, List<SeedMessage>>>, val summary: Summary?)

    private suspend fun past(conversationId: Long, turnId: Long, turns: List<TurnRecord>) = Past(
        turns.filter { it.id < turnId }.map { it.id to it.toSeed() }.filter { it.second.isNotEmpty() },
        history.summary(conversationId),
    )

    /**
     * 会話を作る。要約にない依頼を外すことになるなら、空きを全部使って残す。空きの [share] に収まらなければ、まず直近2回より前のツールの結果を短くし、
     * それでも収まらなければ、古い依頼から外して要約に置き換える。
     * 直前の依頼だけは、話のつながりを保つため、入るなら [share] より長くても残す。
     */
    private suspend fun open(
        active: ModelManager.Active, system: String, past: Past, current: List<SeedMessage>, input: Int, share: Double, style: Style, warm: Boolean = false,
    ): Talk {
        val api = today().let { d -> style.tools.map { it.toOpenApi(d) } }
        val fixed = fixed(system, current, style)
        val room = active.spec.contextTokens - active.spec.limits.generationTokens - fixed - input
        val chosen = choose(past, room, share).let { if (it.lossy && share == 0.5) choose(past, room, 1.0) else it }
        // 画像を読む部品がなければ、画像の代わりに短い文を渡す
        val messages = (chosen.messages + current).map { if (!active.spec.vision && it is SeedMessage.User && it.images.isNotEmpty()) it.shorten() else it }
        val conversation = active.model.open(ConversationSeed(system, api, messages, warm, style.sampling, style.thinkingTokens))
        return Talk(conversation, fixed + chosen.messages.sumOf { it.estimate() }, style)
    }

    /** 履歴のほかに必ず入る分。 */
    private fun fixed(system: String, current: List<SeedMessage>, style: Style): Int {
        val d = today()
        return estimateTokens(system) + style.tools.sumOf { estimateTokens(it.toOpenApi(d).toString()) } + current.sumOf { it.estimate() }
    }

    /** [lossy] は、要約にも入っていない依頼を外したこと。 */
    private class Chosen(val messages: List<SeedMessage>, val lossy: Boolean)

    private fun choose(past: Past, room: Int, share: Double): Chosen {
        val all = past.turns
        val whole = all.flatMap { it.second }
        if (whole.sumOf { it.estimate() } <= room * share) return Chosen(whole, false)
        val short = all.mapIndexed { i, (id, turn) -> id to if (i < all.size - 2) turn.map { it.shorten() } else turn }
        val shortened = short.flatMap { it.second }
        if (shortened.sumOf { it.estimate() } <= room * share) return Chosen(shortened, false)
        val summary = past.summary?.toSeed().orEmpty().takeIf { s -> s.sumOf { it.estimate() } <= room * share / 2 }.orEmpty()
        var used = summary.sumOf { it.estimate() }
        val kept = short.asReversed().withIndex().takeWhile { (i, turn) ->
            used += turn.second.sumOf { it.estimate() }
            used <= room * share || (i == 0 && share >= 0.5 && used <= room)
        }.map { it.value }.asReversed()
        val lastDropped = short.getOrNull(short.size - kept.size - 1) ?: return Chosen(kept.flatMap { it.second }, false)
        return Chosen(summary + kept.flatMap { it.second }, lastDropped.first > (past.summary?.until ?: 0))
    }

    /** いまの会話に続けて要約を書かせ、保存する。別の会話で読ませ直すより早い。入りきらなければ何もしない。 */
    private suspend fun summarize(talk: Talk, conversationId: Long, until: Long, active: ModelManager.Active) {
        val text = StringBuilder()
        var end: ModelEvent.Finished? = null
        try {
            talk.conversation.send(ModelInput.User(SUMMARY_REQUEST), SUMMARY_TOKENS + active.spec.limits.thinkingTokens).collect {
                when (it) { is ModelEvent.TextDelta -> text.append(it.text); is ModelEvent.Finished -> end = it; is ModelEvent.ThoughtDelta -> Unit }
            }
        } catch (e: ModelException.ContextFull) {
            return // 会話状態は変わっていない
        }
        if (text.isNotBlank() && end?.calls.isNullOrEmpty()) history.saveSummary(conversationId, Summary(text.toString().trim().take(400), until))
    }

    private fun SeedMessage.shorten(chars: Int = OLD_RESULT_CHARS): SeedMessage = when (this) {
        is SeedMessage.Model -> this
        is SeedMessage.User -> if (brief == null) this else SeedMessage.User(brief)
        is SeedMessage.Tools -> SeedMessage.Tools(replies.map {
            if (it.json.length <= chars) it
            else ToolReply(it.name, ToolResult.Ok(JsonPrimitive(it.json.take(chars))).toModelJson(chars + 50))
        })
    }

    private suspend fun drop() {
        val h = held ?: return
        held = null
        withContext(NonCancellable) { h.talk.conversation.close() }
    }

    private inner class Working(
        private val active: ModelManager.Active,
        private val conversationId: Long,
        private val turnId: Long,
        private val system: String,
        private var talk: Talk,
    ) : WorkingContext {
        private var share = 1.0

        /** この依頼の内容が会話状態に入ったか。 */
        private var touched = false

        /** 圧縮する前の会話状態。圧縮しても入らずに断ったとき、ここへ戻す。 */
        private var spare: Talk? = null

        override fun fits(input: ModelInput, outputTokens: Int) =
            talk.tokens + input.estimate() + outputTokens <= active.spec.contextTokens

        override suspend fun compact(input: ModelInput, outputTokens: Int) {
            share /= 2
            val turns = history.turns(conversationId)
            val style = talk.style
            val limit = active.spec.contextTokens - active.spec.limits.generationTokens - input.estimate()
            var current = when (input) {
                is ModelInput.User -> emptyList()
                is ModelInput.ToolResults -> turns.first { it.id == turnId }.toPendingSeed()
            }
            // 1つの依頼で何度も調べると、それだけで入りきらなくなる。前に読んだ分から短くする
            if (fixed(system, current, style) > limit) current = current.map { if (it is SeedMessage.Tools) it.shorten(EARLIER_RESULT_CHARS) else it }
            if (fixed(system, current, style) > limit) current = current.map { it.shorten() }
            var past = past(conversationId, turnId, turns)
            // 空き時間に要約できなかった分は、捨てる前にここで書き出させる。どのみち入らない長い発言なら、断るだけなので要らない
            val room = limit - fixed(system, current, style)
            val last = past.turns.lastOrNull()?.first
            var summarized = false
            if (input is ModelInput.User && !touched && spare == null && last != null && room > 0 && choose(past, room, share).lossy) {
                touched = true // 途中で止まったら、この会話状態は使えない
                summarize(talk, conversationId, last, active)
                past = past(conversationId, turnId, turns)
                summarized = true
            }
            withContext(NonCancellable) {
                val next = open(active, system, past, current, input.estimate(), share, style)
                val old = talk
                talk = next
                if (summarized) { old.conversation.close(); touched = false }
                else if (!touched && spare == null) spare = old else old.conversation.close()
            }
        }

        override fun send(input: ModelInput, outputTokens: Int) = flow {
            val before = touched
            touched = true
            try {
                emitAll(talk.conversation.send(input, outputTokens))
            } catch (e: ModelException.ContextFull) {
                touched = before // 送る前に断られたので、何も入っていない
                throw e
            }
        }

        override suspend fun commit() = lock.withLock {
            spare?.conversation?.close()
            keep(talk)
        }

        override suspend fun discard() {
            lock.withLock {
                val before = spare
                if (!touched) {
                    if (before != null) talk.conversation.close()
                    keep(before ?: talk)
                } else {
                    talk.conversation.close()
                    before?.conversation?.close()
                }
            }
        }

        private suspend fun keep(talk: Talk) {
            drop()
            hold(conversationId, active, system, talk)
        }
    }

    companion object {
        /** これから始める会話。最初の発言が来たら、その会話のものとして使う。 */
        const val FRESH = 0L

        /** これを超えたら、空き時間に要約と作り直しをする。 */
        private const val TIDY_AT = 0.7

        /** 次の発言のために空けておく分。 */
        private const val NEXT_INPUT = 500
        private const val SUMMARY_TOKENS = 200
        private const val OLD_RESULT_CHARS = 100

        /** 進行中の依頼で、前に読んだ結果を残す長さ。 */
        private const val EARLIER_RESULT_CHARS = 350
        // 文章でまとめさせると、誰の何のことかが抜けたり混ざったりした。1行に1つの事実を書かせる。
        // 「あなたの名前は」と書かれると、次に読むときアシスタントのことになるので、呼び方も決めておく
        private const val SUMMARY_REQUEST = "あとで思い出せるように、ここまでの会話で利用者が伝えた事実を書き出してください。" +
            "「・利用者の名前は○○」「・利用者の仕事は○○」「・会議は○月○日○時」のように、1行に1つ書きます。「あなた」「私」は使いません。" +
            "前に書き出した事実があれば、すべて残します。一般的な質問とその答え、分からないことは書きません。最大10行。ツールは使わず、書き出しだけを答えてください。"
    }
}

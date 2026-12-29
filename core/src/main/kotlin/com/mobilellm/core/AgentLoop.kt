package com.mobilellm.core

import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 1回の依頼を進める。モデルの出力は提案として扱い、実行してよいかは必ず [gate] と [approver] で決める。 */
class AgentLoop(
    private val context: ContextManager,
    private val gate: ToolGate,
    private val store: ConversationStore,
    private val approver: Approver,
    private val load: StateFlow<LoadLevel>,
    private val limits: Limits,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private val running = Mutex()

    /**
     * 収集を始めると依頼が進み、収集をやめると中断する。
     * [hint] は、前に送られた長い添付から抜き出した、今回の質問に関わる箇所。
     * [allowWhileHot] は、休止の段階だと知ったうえで利用者が続行を選んだとき true にする。
     */
    fun run(conversationId: Long, userText: String, allowWhileHot: Boolean = false, files: List<FileRef> = emptyList(), hint: String = ""): Flow<TurnEvent> = channelFlow {
        if (!running.tryLock()) {
            send(TurnEvent.Busy)
            return@channelFlow
        }
        try {
            Turn(conversationId, userText, files, hint, allowWhileHot, channel).run()
        } finally {
            running.unlock()
        }
    }.buffer(Channel.UNLIMITED) // 画面の描画が遅れても、生成と時間の計測に影響させない

    /** 依頼をここで終える合図。 */
    private class Halt(val end: TurnEnd) : Exception()

    private class Previous(val reply: ToolReply, val effect: Effect, var count: Int = 1)

    private inner class Turn(
        private val conversationId: Long,
        private val userText: String,
        private val files: List<FileRef>,
        private val hint: String,
        private val allowWhileHot: Boolean,
        private val out: SendChannel<TurnEvent>,
    ) {
        private var turnId = 0L
        private var current: TurnState? = null
        private var working: WorkingContext? = null
        private val text = StringBuilder()
        private val thoughts = StringBuilder()

        /** 直前の生成で考えた内容のうち、上限で途中で切れたもの。最後まで考え終わっていれば null。 */
        private var unfinished: String? = null

        /** この依頼で、1つでもツールが済んだか。 */
        private var done = false

        /** 書き込みのツールが済んだか、済んだかもしれないか。 */
        private var acted = false

        /** いまの返答の呼び出しのうち、利用者が許可しなかった数と、その知らせ。 */
        private var refused = 0
        private var refusal = ""

        /** 会話状態にない文で終えたので、次は正本から作り直す。 */
        private var stale = false
        private var timeLeft: Duration = limits.turnTime
        private val previous = HashMap<Pair<String, ToolArgs>, Previous>()

        suspend fun run() {
            state(TurnState.Preparing)
            try {
                turnId = withContext(NonCancellable) { store.beginTurn(conversationId, userText, files) }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                out.send(TurnEvent.Problem(e))
                out.send(TurnEvent.Ended(TurnEnd.Failed(FailReason.Internal)))
                return
            }
            var end: TurnEnd? = null
            try {
                end = untilOverheat { guarded { steps() } }
                    ?: TurnEnd.Cancelled(CancelReason.Overheat, text.toString())
            } finally {
                val decided = end
                    ?: if (currentCoroutineContext().isActive) TurnEnd.Failed(FailReason.Internal, text.toString())
                    else TurnEnd.Cancelled(CancelReason.User, text.toString())
                end = withContext(NonCancellable) { close(decided) }
            }
            out.send(TurnEvent.Ended(end))
        }

        /** 記録を先に確定し、その後で会話状態を確定または破棄する。 */
        private suspend fun close(decided: TurnEnd): TurnEnd {
            var end = decided
            // 残せなくても、返答には影響しない
            if (thoughts.isNotBlank()) runCatching { store.saveThought(turnId, thoughts.trim().take(MAX_THOUGHTS).toString()) }
            try {
                store.endTurn(turnId, end)
            } catch (e: Exception) {
                out.trySend(TurnEvent.Problem(e))
                end = TurnEnd.Failed(FailReason.Internal, end.text)
            }
            val w = working ?: return end
            try {
                if (end is TurnEnd.Completed && !stale) w.commit() else w.discard()
            } catch (e: Exception) {
                out.trySend(TurnEvent.Problem(e))
                // 返答は保存できているので、次の依頼で正本から作り直せばよい
                if (end is TurnEnd.Completed) runCatching { w.discard() }
            }
            return end
        }

        /** 停止の段階になったら [block] を止めて null を返す。 */
        private suspend fun untilOverheat(block: suspend () -> TurnEnd): TurnEnd? = coroutineScope {
            var overheated = false
            val work = async { block() }
            val watch = launch {
                load.first { it == LoadLevel.Stop }
                overheated = true
                work.cancel()
            }
            try {
                work.await()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (overheated) null else throw e
            } finally {
                watch.cancel()
            }
        }

        private suspend fun guarded(block: suspend () -> TurnEnd): TurnEnd = try {
            block()
        } catch (e: Halt) {
            e.end
        } catch (e: ModelException) {
            out.send(TurnEvent.Problem(e))
            fail(if (e is ModelException.ContextFull) FailReason.ContextFull else FailReason.EngineBroken)
        } catch (e: Exception) {
            // 部品が勝手に投げた取り消しを、利用者の中断と取り違えない
            currentCoroutineContext().ensureActive()
            out.send(TurnEvent.Problem(e))
            fail(FailReason.Internal)
        }

        private suspend fun steps(): TurnEnd {
            timed { working = context.begin(conversationId, turnId) }
            var input: ModelInput = userSeed(hint + lead() + userText, files).let { ModelInput.User(it.text, it.images) }
            var malformed = 0
            var nudged = false
            var wrote = false
            var called = false
            var sentToWeb = false
            var sentToPage = false
            var readPage = false
            val page = Claims.url(userText)?.takeIf { gate.ready(ResearchTools.readPage.name) }
            for (step in 1..limits.modelCalls) {
                pauseIfHot()
                val reply = timed { generate(step, input) }.let { r ->
                    val written = if (r.calls.isEmpty() && r.stop == StopReason.Complete) Claims.salvage(text.toString(), gate.names) else null
                    if (written == null) r else {
                        out.send(TurnEvent.Withdrawn(step))
                        text.clear()
                        r.copy(calls = listOf(written))
                    }
                }
                if (reply.calls.isEmpty()) {
                    // 操作は済んでいるので、失敗とは扱わない。やり直すと二重に実行してしまう
                    if (text.isBlank()) return if (done) TurnEnd.Completed("", truncated = false) else fail(FailReason.EmptyReply)
                    if (page != null && !readPage && !sentToPage && step < limits.modelCalls) {
                        sentToPage = true
                        out.send(TurnEvent.Withdrawn(step))
                        input = ModelInput.User(Claims.nudgePage(userText, page))
                        continue
                    }
                    if (!called && !sentToWeb && page == null && step < limits.modelCalls && files.isEmpty() && hint.isEmpty() &&
                        gate.ready(ResearchTools.webSearch.name) && Claims.needsWeb(userText)) {
                        sentToWeb = true
                        out.send(TurnEvent.Withdrawn(step))
                        input = ModelInput.User(Claims.nudgeWeb(userText))
                        continue
                    }
                    if (!wrote && reply.stop == StopReason.Complete && gate.ready(MemoryTool.SPEC.name) && Claims.asksToRemember(userText)) {
                        if (!nudged && step < limits.modelCalls) {
                            nudged = true
                            out.send(TurnEvent.Withdrawn(step))
                            input = ModelInput.User(Claims.nudgeRemember(userText))
                            continue
                        }
                        if (Claims.saysRemembered(text.toString())) return fail(FailReason.NotActed)
                    }
                    if (reply.stop == StopReason.Complete && Claims.unbacked(userText, text.toString(), gate.names, wrote, called)) {
                        if (nudged || step == limits.modelCalls) return fail(FailReason.NotActed)
                        nudged = true
                        out.send(TurnEvent.Withdrawn(step))
                        input = ModelInput.User(Claims.nudge(userText))
                        continue
                    }
                    // 拒否や失敗の後に「登録しました」と答えたもの。画面と正本に、うその記録を残さない
                    if (wrote && !acted && Claims.falselyFinished(userText, text.toString())) {
                        if (nudged || step == limits.modelCalls) return fail(FailReason.NotActed)
                        nudged = true
                        out.send(TurnEvent.Withdrawn(step))
                        input = ModelInput.User(Claims.CORRECTION)
                        continue
                    }
                    // 操作の報告は、確かめ直しても同じことを言うだけなので省く
                    if (reply.stop == StopReason.Complete && !wrote) review(step, called)
                    return TurnEnd.Completed(text.toString(), truncated = reply.stop != StopReason.Complete)
                }
                called = true
                readPage = readPage || reply.calls.any { it.name == ResearchTools.readPage.name }
                if (reply.calls.any { gate.writes(it.name) }) wrote = true
                // 途中で切れた呼び出しは、引数が欠けているおそれがある
                if (reply.stop != StopReason.Complete) return fail(FailReason.TruncatedCall)

                state(TurnState.Checking)
                val messageId = store.addCalls(turnId, text.toString(), reply.calls)
                text.clear() // ここまでの文章は保存した。TurnEnd に入れるのは、まだ保存していない分だけ
                // 結果を読ませる機会がもうないので、実行せずに終える
                if (step == limits.modelCalls) {
                    reply.calls.forEach { skip(messageId, it, "モデルを呼ぶ回数の上限に達したため、実行しませんでした。") }
                    return fail(FailReason.CallLimit)
                }
                val checked = reply.calls.take(limits.callsPerReply).map { it to check(it) }
                malformed = if (checked.any { (_, v) -> v is Verdict.Reject && v.malformed }) malformed + 1 else 0
                if (malformed >= limits.malformedReplies) {
                    reply.calls.forEach { skip(messageId, it, "呼び出しの形が崩れているため、実行しませんでした。") }
                    return fail(FailReason.MalformedCall)
                }

                val replies = ArrayList<ToolReply>()
                refused = 0
                checked.forEachIndexed { i, (call, verdict) ->
                    if (i > 0) state(TurnState.Checking)
                    replies += handle(messageId, call, verdict)
                }
                reply.calls.drop(limits.callsPerReply).forEach {
                    replies += skip(messageId, it, "一度に呼べるツールは${limits.callsPerReply}件までなので、実行しませんでした。")
                }
                // 断られただけなら、モデルに言わせない。「登録しました」「権限がない」と書くことがあり、12B では時間もかかる
                if (refused == replies.size) {
                    stale = true
                    text.append(refusal)
                    out.send(TurnEvent.TextDelta(step + 1, refusal))
                    return TurnEnd.Completed(refusal, truncated = false)
                }
                input = ModelInput.ToolResults(replies)
            }
            error("ここには来ない")
        }

        /**
         * できた答えを、もう一度考えて確かめさせる。直すところがなくなるまで繰り返す。
         * - 考えが上限で途中で切れていたら、続きから考えさせ、出た答えに替える。最初から考え直しても、同じ所で切れるだけだからである。
         * - 最後まで考えた答えは、別のやり方で考え直させる。違う答えが出ても、もう一度確かめて同じになるまで替えない。
         *   小さいモデルは、見直しのほうで間違えることもあるからである。
         * うまくいかなければ、いまの答えのまま終える。見直しのせいで、できていた答えを失わせない。
         */
        private suspend fun review(first: Int, called: Boolean) {
            var shown = first
            var solid = unfinished == null
            var other: String? = null // 確かめている途中の、別の答え
            suspend fun adopt(answer: String, step: Int) {
                think("\n答えを直しました。直す前の答え:\n$text")
                out.send(TurnEvent.Withdrawn(shown))
                text.clear(); text.append(answer)
                shown = step
                out.send(TurnEvent.TextDelta(shown, answer))
            }
            for (round in 1..limits.reviews) {
                val hot = load.value
                val rest = unfinished
                val begun = rest != null || other != null
                if (!allowWhileHot && (hot >= LoadLevel.Pause || (hot == LoadLevel.Reduced && round > 1 && !begun))) break
                val input = ModelInput.User(if (rest == null) REVIEW else proceed(rest))
                val tokens = tokens()
                val w = checkNotNull(working)
                if (!w.fits(input, tokens)) break
                think(if (rest == null) "\n\n― 見直し ${round}回目 ―\n" else "\n\n― 続きを考える（見直し ${round}回目） ―\n")
                val answer = StringBuilder()
                val reply = try {
                    timed { send(w, first + round, input, tokens, TurnState.Reviewing(round), answer) }
                } catch (e: ModelException.ContextFull) {
                    break // 送る前に断られただけで、会話状態は変わっていない
                } catch (e: Halt) {
                    stale = true // 時間切れ。途中まで進んだ会話状態は使えない
                    return
                } catch (e: ModelException) {
                    out.send(TurnEvent.Problem(e))
                    stale = true
                    return
                }
                val fixed = answer.toString().trim()
                val next = plain(fixed)
                val kept = reply.calls.isEmpty() && next.startsWith(UNCHANGED)
                if (reply.calls.isNotEmpty() || reply.stop != StopReason.Complete || next.isEmpty() ||
                    (!kept && Claims.unbacked(userText, fixed, gate.names, wrote = false, called = called))) {
                    stale = true // 採らなかった文が会話状態に残っている
                    return
                }
                val done = unfinished == null
                val pending = other
                when {
                    // 下書きが考えの途中で書いたものなら、続きを考えた答えのほうを採る
                    !solid -> {
                        val same = kept || next == plain(text)
                        if (!same) adopt(fixed, first + round)
                        solid = done
                        if (same && done) { think("\n直すところはありませんでした。"); return }
                    }
                    next == plain(text) || (kept && pending == null) -> {
                        think("\n直すところはありませんでした。")
                        return
                    }
                    !done -> {} // 考えの途中で書いた別の答えは、まだ信用しない
                    pending != null && (kept || next == plain(pending)) -> {
                        adopt(if (kept) pending else fixed, first + round)
                        return
                    }
                    else -> { think("\n別の答えが出たので、もう一度確かめます:\n$fixed"); other = fixed }
                }
            }
            // 最後まで確かめられなかった別の答えは採らない。会話状態にはその文が残っているので、正本から作り直す
            if (solid && (other != null || unfinished != null)) {
                think("\n確かめきれなかったので、元の答えのままにします。")
                stale = true
            }
        }

        /** 調べないと答えられない発言なら、先にそう伝える。答えてから言い直させると、そのぶん待たせる。 */
        private fun lead(): String = when {
            Claims.url(userText) != null && gate.ready(ResearchTools.readPage.name) -> "（URL のページは read_page で読めます。読んでから答えてください）\n"
            files.isEmpty() && hint.isEmpty() && Claims.needsWeb(userText) && gate.ready(ResearchTools.webSearch.name) -> "（web_search で調べてから答えてください）\n"
            Claims.asksToRemember(userText) && gate.ready(MemoryTool.SPEC.name) -> "（remember で記憶してください）\n"
            else -> ""
        }

        private suspend fun think(part: String) {
            thoughts.append(part)
            out.send(TurnEvent.ThoughtDelta(part))
        }

        private suspend fun check(call: RawToolCall): Verdict {
            val verdict = gate.check(call)
            if (verdict !is Verdict.Reject || !verdict.blocked) return verdict
            state(TurnState.AwaitingPermission(call.name))
            withTimeoutOrNull(limits.approvalTime) { gate.obtain(call.name) }
            state(TurnState.Checking)
            return gate.check(call)
        }

        /** 1回分を生成する。入りきらなければ、圧縮して1回だけ送り直す。 */
        private suspend fun generate(step: Int, input: ModelInput): ModelEvent.Finished {
            val w = checkNotNull(working)
            val tokens = tokens()
            if (thoughts.isNotBlank()) think("\n\n")
            if (!w.fits(input, tokens)) {
                state(TurnState.Preparing)
                w.compact(input, tokens)
            }
            return try {
                send(w, step, input, tokens)
            } catch (e: ModelException.ContextFull) {
                state(TurnState.Preparing)
                w.compact(input, tokens)
                send(w, step, input, tokens)
            }
        }

        private fun tokens() = limits.thinkingTokens + if (load.value == LoadLevel.Normal) limits.outputTokens else limits.reducedOutputTokens

        /** [draft] を渡すと、書いた文を画面に出さず、そこに溜める。 */
        private suspend fun send(w: WorkingContext, step: Int, input: ModelInput, tokens: Int, now: TurnState = TurnState.Generating, draft: StringBuilder? = null): ModelEvent.Finished {
            state(now)
            if (draft == null) text.clear()
            val from = thoughts.length
            var finished: ModelEvent.Finished? = null
            val start = clock.markNow()
            var first: Long? = null
            try {
                w.send(input, tokens).collect { event ->
                    when (event) {
                        is ModelEvent.TextDelta -> {
                            if (first == null) first = start.elapsedNow().inWholeMilliseconds
                            // 考えた後の返答を、空行から始めるモデルがある
                            val said = if (draft == null && text.isEmpty()) event.text.trimStart() else event.text
                            (draft ?: text).append(said)
                            if (draft == null && said.isNotEmpty()) out.send(TurnEvent.TextDelta(step, said))
                        }
                        is ModelEvent.ThoughtDelta -> think(event.text)
                        is ModelEvent.Finished -> finished = event
                    }
                }
            } catch (e: ModelException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                throw ModelException.EngineBroken(e)
            }
            val f = finished ?: throw ModelException.EngineBroken(IllegalStateException("終了の通知がないまま生成が止まった"))
            // 出力の数には考えた分も入る。日本語はおよそ1字0.6トークン
            val thought = f.stats.outputTokens - (draft ?: text).length * 0.6
            unfinished = thoughts.substring(from).trim().takeIf { limits.thinkingTokens > 0 && it.isNotEmpty() && thought >= limits.thinkingTokens * 0.97 }
            out.send(TurnEvent.Generated(f.stats, f.stop, first, start.elapsedNow().inWholeMilliseconds))
            return f
        }

        private suspend fun handle(messageId: Long, call: RawToolCall, verdict: Verdict): ToolReply {
            val (tool, args) = when (verdict) {
                is Verdict.Reject -> return skip(messageId, call, verdict.reasonForModel)
                is Verdict.Run -> verdict.tool to verdict.args
                is Verdict.Ask -> verdict.tool to verdict.args
            }
            val key = call.name to args
            previous[key]?.let {
                it.count++
                val repeated = it.count >= limits.sameCalls
                record(messageId, call.name, args.json.toString(), ToolState.Rejected, it.reply.json)
                if (repeated) throw Halt(fail(FailReason.RepeatedCall))
                return it.reply
            }

            val json = args.json.toString()
            val toolId: Long
            if (verdict is Verdict.Ask) {
                toolId = store.addTool(turnId, messageId, call.name, json, ToolState.Waiting)
                val refusal = askApproval(toolId, ApprovalRequest(call.name, verdict.preview, args))
                    // 待っている間に、設定や権限が変わっていないか
                    ?: gate.blockedReason(call.name)?.let { ToolState.Rejected to it }
                if (refusal != null) {
                    val (state, reason) = refusal
                    if (state == ToolState.Denied) refused++
                    val reply = ToolReply(call.name, ToolResult.Fail(reason).toModelJson(limits.toolResultChars))
                    store.updateTool(toolId, state, reply.json)
                    out.send(TurnEvent.ToolRecord(call.name, json, state))
                    previous[key] = Previous(reply, tool.spec.effect)
                    return reply
                }
                withContext(NonCancellable) { store.updateTool(toolId, ToolState.Running, null) }
            } else {
                toolId = withContext(NonCancellable) {
                    store.addTool(turnId, messageId, call.name, json, ToolState.Running)
                }
            }
            val reply = execute(toolId, tool, args)
            // 書き込みの後は、前に読んだ内容が古くなっているかもしれない
            if (tool.spec.effect == Effect.Write) previous.values.removeIf { it.effect == Effect.Read }
            previous[key] = Previous(reply, tool.spec.effect)
            return reply
        }

        /** 承認されたら null、されなければ記録する状態とモデルに返す理由。 */
        private suspend fun askApproval(toolId: Long, request: ApprovalRequest): Pair<ToolState, String>? {
            var answered = false
            try {
                state(TurnState.AwaitingApproval(request))
                val approved = withTimeoutOrNull(limits.approvalTime) { approver.ask(request) }
                answered = true
                return when (approved) {
                    true -> null
                    false -> {
                        this.refusal = "許可されなかったため、実行していません。"
                        ToolState.Denied to "実行していません。利用者が許可しなかったため、何も追加・保存されていません。同じ操作をもう一度提案しないでください。"
                    }
                    null -> {
                        this.refusal = "許可を待つ時間が過ぎたため、実行していません。"
                        ToolState.Denied to "実行していません。許可を待つ時間が過ぎたため、何も追加・保存されていません。"
                    }
                }
            } finally {
                if (!answered) withContext(NonCancellable) { store.updateTool(toolId, ToolState.Rejected, null) }
            }
        }

        private suspend fun execute(toolId: Long, tool: Tool, args: ToolArgs): ToolReply {
            val write = tool.spec.effect == Effect.Write
            // 止まった場合の状態。書き込みは、済んだかどうか分からない
            val interrupted = if (write) ToolState.Unknown else ToolState.Failed
            var outcome = ToolState.Failed
            var reply: ToolReply? = null
            var source: String? = null
            try {
                currentCoroutineContext().ensureActive()
                state(TurnState.RunningTool(tool.spec.name))
                outcome = interrupted
                val result = timed {
                    try {
                        withTimeoutOrNull(limits.toolTime) { tool.execute(args) }
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        out.send(TurnEvent.Problem(e))
                        null
                    }
                }
                val shown = when (result) {
                    is ToolResult.Ok -> result.also { outcome = ToolState.Done; done = true; source = it.source }
                    is ToolResult.Fail -> result.also { outcome = ToolState.Failed }
                    null -> ToolResult.Fail(
                        if (write) "結果を確認できませんでした。実行済みかもしれないので、やり直さず、利用者に確認を頼んでください。"
                        else "時間切れか異常のため、読み取れませんでした。")
                }
                return ToolReply(tool.spec.name, shown.toModelJson(if (tool.spec.longResult) limits.longResultChars else limits.toolResultChars)).also { reply = it }
            } finally {
                if (write && outcome != ToolState.Failed) acted = true
                withContext(NonCancellable) { store.updateTool(toolId, outcome, reply?.json, source) }
                out.trySend(TurnEvent.ToolRecord(tool.spec.name, args.json.toString(), outcome, source))
            }
        }

        /** 実行しなかった呼び出しを記録し、理由をモデルに返す形にする。 */
        private suspend fun skip(messageId: Long, call: RawToolCall, reason: String): ToolReply {
            val reply = ToolReply(call.name, ToolResult.Fail(reason).toModelJson(limits.toolResultChars))
            record(messageId, call.name, call.args.toString(), ToolState.Rejected, reply.json)
            return reply
        }

        private suspend fun record(messageId: Long, name: String, args: String, state: ToolState, reply: String) {
            val id = store.addTool(turnId, messageId, name, args, state)
            store.updateTool(id, state, reply)
            out.send(TurnEvent.ToolRecord(name, args, state))
        }

        private suspend fun pauseIfHot() {
            if (allowWhileHot || load.value != LoadLevel.Pause) return
            state(TurnState.Paused)
            load.first { it != LoadLevel.Pause }
        }

        /** 依頼全体の持ち時間を使って [block] を進める。承認待ちと一時停止は、この外で待つ。 */
        private suspend fun <T> timed(block: suspend () -> T): T {
            val start = clock.markNow()
            try {
                // block が null を返した場合と時間切れを区別するため、包んで受け取る
                val result = withTimeoutOrNull(timeLeft) { Result.success(block()) }
                    ?: throw Halt(TurnEnd.Cancelled(CancelReason.TimeLimit, text.toString()))
                return result.getOrThrow()
            } finally {
                timeLeft -= start.elapsedNow()
            }
        }

        /** 状態が変わったときだけ知らせる。 */
        private suspend fun state(state: TurnState) {
            if (state == current) return
            current = state
            out.send(TurnEvent.State(state))
        }

        private fun fail(reason: FailReason) = TurnEnd.Failed(reason, text.toString())
    }

    private companion object {
        const val MAX_THOUGHTS = 20_000
        const val UNCHANGED = "変更なし"

        // 「見直して」とだけ頼むと前の考えをなぞるだけになるので、別のやり方で解き直させる
        const val REVIEW = "いまの答えを送る前に、自分で確かめてください。前の考えをなぞらず、別のやり方で最初から考え直し、" +
            "計算の誤り、条件の見落とし、事実の誤り、答え忘れがないかを見ます。直すところがなければ「変更なし」とだけ書いてください。" +
            "あれば、直した答えの全文だけを書いてください。見直したことには触れないでください。ツールは使いません。"

        /** 途中で切れた考えの終わりの部分を渡して、続きを考えさせる。考えた内容は会話状態に残らないので、渡さないと続けられない。 */
        fun proceed(thought: String) = "いまの答えは、考えが途中で切れたまま書いたものなので、間違っているかもしれません。次は、途中まで考えた内容の終わりの部分です。\n---\n" +
            thought.takeLast(REST_CHARS).let { if (thought.length > REST_CHARS) it.substringAfter('\n', it) else it } +
            "\n---\nここまでに分かったことはやり直さずに使い、この続きから最後まで、短く考えてください。" +
            "考え終えたら、答えの全文だけを書いてください。考えが途中で切れたことや、見直したことには触れないでください。ツールは使いません。"

        private const val REST_CHARS = 1500

        /** 記号や空白の違いを無視して比べるための形。 */
        fun plain(s: CharSequence) = s.filter { it.isLetterOrDigit() }.toString()
    }
}

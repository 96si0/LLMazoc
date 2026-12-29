package com.mobilellm.core

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** 1回の依頼の上限（設計書 5.2）。 */
data class Limits(
    val modelCalls: Int,
    val turnTime: Duration,
    val outputTokens: Int = 512,
    val reducedOutputTokens: Int = 256,
    /** 答える前に考える分。返答の分とは別に数える。 */
    val thinkingTokens: Int = 0,
    val callsPerReply: Int = 3,
    /** 同じ名前・同じ引数の呼び出しが、この回数に達したら終える。それより前の2回目以降は、前の結果を返す。 */
    val sameCalls: Int = 3,
    val malformedReplies: Int = 2,
    val toolTime: Duration = 10.seconds,
    val approvalTime: Duration = 5.minutes,
    val toolResultChars: Int = 400,
    /** Web のページや長い文書など、長い結果の上限。 */
    val longResultChars: Int = 1300,
    /** 答えができた後に、自分で確かめて直す回数の上限。 */
    val reviews: Int = 0,
) {
    /** 1回の生成のために空けておく分。 */
    val generationTokens get() = outputTokens + thinkingTokens

    init {
        require(modelCalls > 0 && outputTokens > 0 && reducedOutputTokens > 0 && callsPerReply > 0)
        require(sameCalls > 1 && malformedReplies > 0)
    }

    companion object {
        val Gemma12B = Limits(modelCalls = 4, turnTime = 300.seconds)
        val GemmaE2B = Limits(modelCalls = 6, turnTime = 120.seconds)
    }
}

/** 端末の負荷の段階（設計書 5.7）。 */
enum class LoadLevel { Normal, Reduced, Pause, Stop }

/** 進行中の状態（設計書 7章）。終わりは [TurnEnd] で表す。 */
sealed interface TurnState {
    data object Preparing : TurnState
    data object Generating : TurnState
    data object Checking : TurnState

    /** ツールに要る端末の権限を、利用者に求めている。 */
    data class AwaitingPermission(val toolName: String) : TurnState
    data class AwaitingApproval(val request: ApprovalRequest) : TurnState
    data class RunningTool(val name: String) : TurnState
    data object Paused : TurnState

    /** 答えを自分で確かめ、必要なら直している。[round] は何回目か。 */
    data class Reviewing(val round: Int) : TurnState
}

sealed interface TurnEnd {
    /** 最後の生成の文章。ツールの呼び出しと一緒に保存した分は含まない。 */
    val text: String

    /** [truncated] なら、上限で途中で切れている。 */
    data class Completed(override val text: String, val truncated: Boolean) : TurnEnd
    data class Failed(val reason: FailReason, override val text: String = "") : TurnEnd
    data class Cancelled(val reason: CancelReason, override val text: String = "") : TurnEnd
}

enum class FailReason {
    CallLimit, RepeatedCall, MalformedCall, TruncatedCall, EmptyReply, ContextFull, EngineBroken, Internal,

    /** ツールを呼ばずに、操作したように答えた。言い直させても変わらなかった。 */
    NotActed,
}

/** [AppClosed] は、アプリが終了して途中で終わった依頼。次の起動で付ける。 */
enum class CancelReason { User, TimeLimit, Overheat, AppClosed }

sealed interface TurnEvent {
    data class State(val state: TurnState) : TurnEvent

    /** [step] は何回目の生成か。ツールを呼ぶ前の文章と最後の返答を、画面で分けられるようにする。 */
    data class TextDelta(val step: Int, val text: String) : TurnEvent

    /** [step] の文章を取り消す。言い直させるので、画面からも消す。 */
    data class Withdrawn(val step: Int) : TurnEvent

    /** 実際の実行記録。モデルの文章とは別に必ず表示する。 */
    data class ToolRecord(val name: String, val args: String, val state: ToolState, val source: String? = null) : TurnEvent

    /** 答える前や見直しで考えた内容。答えとは分けて見せる。 */
    data class ThoughtDelta(val text: String) : TurnEvent

    /** 1回の生成の記録。[firstMillis] は最初の文字が出るまでの時間。 */
    data class Generated(val stats: GenStats, val stop: StopReason, val firstMillis: Long?, val totalMillis: Long) : TurnEvent

    /** 原因の調査用。画面には出さない。 */
    data class Problem(val cause: Throwable) : TurnEvent
    data class Ended(val end: TurnEnd) : TurnEvent

    /** 別の依頼を処理中なので、何もせずに終えた。 */
    data object Busy : TurnEvent
}

data class ApprovalRequest(val toolName: String, val preview: String, val args: ToolArgs)

/** 利用者に承認を求める。待つ時間の上限はループが管理する。 */
fun interface Approver {
    suspend fun ask(request: ApprovalRequest): Boolean
}

/** 記録上の状態。Running のまま残っていたら、落ちた後の復元で Unknown にする。 */
enum class ToolState { Rejected, Waiting, Denied, Running, Done, Failed, Unknown }

/** 会話の正本。どの操作も、動作の前に記録を終えてから戻ること。 */
interface ConversationStore {
    /** 依頼と利用者の発言を保存し、依頼の番号を返す。 */
    suspend fun beginTurn(conversationId: Long, userText: String, files: List<FileRef> = emptyList()): Long

    /** ツールの呼び出しを含む返答を保存し、発言の番号を返す。 */
    suspend fun addCalls(turnId: Long, text: String, calls: List<RawToolCall>): Long
    suspend fun addTool(turnId: Long, messageId: Long, name: String, args: String, state: ToolState): Long

    /** [reply] は、モデルに返した内容。まだなければ null。 */
    suspend fun updateTool(toolId: Long, state: ToolState, reply: String?, source: String? = null)

    /** 考えた内容を残す。後で見返すためのもので、モデルには渡さない。 */
    suspend fun saveThought(turnId: Long, text: String)

    /** 依頼の終わりと、最後の文章を1度に保存する。 */
    suspend fun endTurn(turnId: Long, end: TurnEnd)
}

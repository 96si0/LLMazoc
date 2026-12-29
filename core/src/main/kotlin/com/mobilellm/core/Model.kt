package com.mobilellm.core

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/** モデルに渡すもの。ツールの結果は、件数によらず必ず1回にまとめて渡す。 */
sealed interface ModelInput {
    /** [images] は、端末の中に置いた画像ファイルの場所。 */
    data class User(val text: String, val images: List<String> = emptyList()) : ModelInput
    data class ToolResults(val replies: List<ToolReply>) : ModelInput
}

data class ToolReply(val name: String, val json: String)

sealed interface ModelEvent {
    data class TextDelta(val text: String) : ModelEvent

    /** 答える前に考えた内容。返答には含めない。 */
    data class ThoughtDelta(val text: String) : ModelEvent

    /** 1回の生成の終わり。必ず最後に1度だけ流れる。 */
    data class Finished(
        val calls: List<RawToolCall>,
        val stop: StopReason,
        val stats: GenStats = GenStats(),
    ) : ModelEvent
}

enum class StopReason { Complete, OutputLimit, ContextFull }

data class GenStats(val inputTokens: Int = 0, val outputTokens: Int = 0, val contextTokens: Int = 0)

/** モデルが出したままの呼び出し。[args] は、引数を JSON として読み取れなかったとき null。 */
data class RawToolCall(val name: String, val args: JsonObject?)

/** 推論の異常。エンジン固有の例外は、engine モジュールがこのどちらかに直してから投げる。 */
sealed class ModelException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** 入力が文脈に入りきらず、生成を始める前に断られた。会話状態は変わっていない。 */
    class ContextFull : ModelException("入力が文脈の容量を超えています")
    class EngineBroken(cause: Throwable? = null) : ModelException("推論エンジンの異常", cause)
}

/** 会話状態の作成・圧縮・破棄を受け持つ。 */
interface ContextManager {
    /**
     * 依頼に使う会話状態を渡す。続きから使えるものがなければ、正本から作り直す。
     * [turnId] の発言はこれから送るので、作り直しには含めない。
     * 途中で取り消されたら呼び出し側には何も渡らないので、作りかけの会話状態は自分で閉じる。
     */
    suspend fun begin(conversationId: Long, turnId: Long): WorkingContext
}

/** 1回の依頼だけで使う会話状態。[commit] か [discard] のどちらかを必ず1度呼ぶ。 */
interface WorkingContext {
    /** [input] と [outputTokens] の余白が、圧縮せずに入るか。 */
    fun fits(input: ModelInput, outputTokens: Int): Boolean

    /**
     * 古い内容を減らし、正本から作り直す。
     * [input] はこれから送るものなので、正本に保存済みでも作り直しには含めない。
     * 見積もりが外れて [ModelException.ContextFull] になった後にも呼ばれるので、そのときは前より小さくする。
     * どうしても入らなければ [ModelException.ContextFull] を投げる。
     */
    suspend fun compact(input: ModelInput, outputTokens: Int)

    /** 収集をやめると生成も止まる。その後、この会話状態は使えない。 */
    fun send(input: ModelInput, outputTokens: Int): Flow<ModelEvent>

    suspend fun commit()

    /** この依頼で何かを送っていたら会話状態を捨て、次は正本から作り直す。 */
    suspend fun discard()
}

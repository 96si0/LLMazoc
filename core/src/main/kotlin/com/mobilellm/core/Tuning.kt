package com.mobilellm.core

import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.seconds

/** 次の語の選び方。初期値は、Gemma 4 の配布元が全用途に勧める値。E2B の Top-k だけは違う。 */
data class Sampling(
    /** 確率の高い順に、何語までを候補にするか。1 なら、いつも最も確率の高い語を選ぶ。null なら [ModelSpec.topK] を使う。 */
    val topK: Int? = null,
    /** 確率の合計がこの値になるまでの語を候補にする。 */
    val topP: Double = 0.95,
    /** 高いほど、確率の低い語も選ばれやすい。 */
    val temperature: Double = 1.0,
    /** 乱数の種。null なら会話ごとに変える。 */
    val seed: Int? = null,
) {
    init {
        require((topK == null || topK in 1..MAX_TOP_K) && topP > 0 && topP <= 1 && temperature in 0.0..MAX_TEMPERATURE)
    }

    fun topK(spec: ModelSpec) = topK ?: spec.topK

    companion object {
        const val MAX_TOP_K = 128
        const val MAX_TEMPERATURE = 2.0

        /** 配布元が勧める値。 */
        const val RECOMMENDED_TOP_K = 64

        /** 毎回同じ答えになる。計測で使ってきた設定。 */
        val Steady = Sampling(topK = 1, topP = 1.0)
    }
}

/** 利用者が変えられる、返答の作り方。[apply] でモデルの設定に反映する。 */
data class Tuning(
    val sampling: Sampling = Sampling(),
    /** 答える前に考える分の上限。0 なら考えずに答える。 */
    val thinkingTokens: Int = 0,
    val outputTokens: Int = 512,
    val contextTokens: Int = 4096,
    val mtp: Boolean = true,
    /** 指示文の後に付け足す。 */
    val instructions: String = "",
    /** じっくり考える。よく考えてから答え、その答えを確かめて直す。 */
    val deep: Boolean = false,
    /** [deep] のときに、答えを確かめて直す回数の上限。 */
    val reviews: Int = 2,
    /** Web を調べてよいか。 */
    val web: Boolean = false,
    /** 会話をまたいで覚えたことを使い、モデルからも覚える提案をさせるか。 */
    val memory: Boolean = false,
) {
    init {
        require(thinkingTokens >= 0 && outputTokens > 0 && contextTokens >= 4096 && reviews in 0..MAX_REVIEWS && instructions.length <= MAX_INSTRUCTIONS)
    }

    /** 初期値のままなら、[spec] を変えない。 */
    fun apply(spec: ModelSpec): ModelSpec {
        val context = spec.context(contextTokens)
        val thinking = if (spec.thinking) thinkingRoom(context) else 0
        // 文脈長が短いモデルで、返答の分だけで埋まるのを防ぐ
        val output = min(outputTokens, context / 4)
        // 1回の生成が延びる分だけ、依頼全体の制限時間も延ばす
        val more = thinking + max(0, output - spec.limits.outputTokens)
        val rounds = if (deep && spec.thinking) reviews else 0
        val calls = spec.limits.modelCalls + if (web) WEB_CALLS else 0
        return spec.copy(contextTokens = context, mtp = spec.mtp && mtp, limits = spec.limits.copy(
            outputTokens = output, reducedOutputTokens = min(spec.limits.reducedOutputTokens, output), thinkingTokens = thinking,
            modelCalls = calls, reviews = rounds, longResultChars = (spec.limits.longResultChars.toLong() * context / 4096).toInt(),
            turnTime = spec.limits.turnTime * calls / spec.limits.modelCalls + (calls * more / SLOWEST_PER_SECOND).seconds +
                (rounds * (thinking + output) / SLOWEST_PER_SECOND).seconds +
                // 会話を最初から読み直すときは、長い分だけ時間がかかる
                (max(0, context - spec.contextTokens) / SLOWEST_READ_PER_SECOND).seconds,
        ))
    }

    /** 考える分と返答で文脈を使い切り、会話を覚えておけなくなるのを防ぐ。 */
    fun thinkingRoom(context: Int) = min(if (deep) max(thinkingTokens, DEEP_THINKING) else thinkingTokens, max(0, context * 3 / 8 - outputTokens))

    companion object {
        const val MAX_INSTRUCTIONS = 300
        const val MAX_REVIEWS = 4

        /** 256 では考えが途中で切れ、誤ったまま答えた。 */
        const val DEEP_THINKING = 1024

        /** 検索してページを読む分、モデルを呼べる回数を増やす。 */
        private const val WEB_CALLS = 2

        /** 12B が熱いときの、控えめに見た生成の速さ。 */
        private const val SLOWEST_PER_SECOND = 6

        /** 同じく、入力を読む速さ。 */
        private const val SLOWEST_READ_PER_SECOND = 20
    }
}

package com.mobilellm.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TuningTest {
    private val all = listOf(Models.Gemma12B, Models.GemmaE2B, Models.GemmaE2BCpu)

    @Test fun TopKは決めなければモデルごとの初期値にする() {
        assertEquals(listOf(64, 1, 1), all.map { Tuning().sampling.topK(it) })
        assertEquals(listOf(40, 40, 40), all.map { Sampling(topK = 40).topK(it) })
    }

    @Test fun 初期値は配布元の推奨値で考えない() {
        assertEquals(0.95 to 1.0, Tuning().sampling.run { topP to temperature })
        assertEquals(0, Tuning().thinkingTokens)
        all.forEach { assertEquals(it, Tuning().apply(it)) }
    }

    @Test fun どの組み合わせでも会話を覚える余地を残す() {
        for (spec in all) for (think in listOf(0, 256, 512, 1024)) for (out in 128..1024 step 128) for (context in listOf(4096, 6144, 8192)) {
            val s = Tuning(thinkingTokens = think, outputTokens = out, contextTokens = context).apply(spec)
            assertTrue(s.contextTokens <= spec.maxContextTokens)
            assertTrue(s.limits.generationTokens * 2 <= s.contextTokens, "$think/$out/$context")
            assertEquals(out, s.limits.outputTokens)
            assertTrue(s.limits.reducedOutputTokens <= out)
            assertTrue(s.limits.turnTime >= spec.limits.turnTime)
        }
    }

    @Test fun MTPを使えない構成では設定がオンでも使わない() = assertEquals(false, Tuning(mtp = true).apply(Models.GemmaE2BCpu).mtp)

    @Test fun 長く考えるほど制限時間を延ばす() {
        val t = Tuning(thinkingTokens = 1024)
        assertTrue(t.apply(Models.Gemma12B).limits.turnTime > Models.Gemma12B.limits.turnTime)
    }

    @Test fun 動かないと分かっている文脈長は使わない() {
        val t = Tuning(contextTokens = 6144)
        assertEquals(4096, t.apply(Models.Gemma12B).contextTokens)
        assertEquals(6144, t.apply(Models.GemmaE2B).contextTokens)
        assertEquals(8192, Tuning(contextTokens = 8192).apply(Models.Gemma12B).contextTokens)
    }

    @Test fun 文脈長を増やしたら読み直す時間も見込む() {
        val limits = Tuning(contextTokens = 8192).apply(Models.Gemma12B).limits
        assertTrue(limits.turnTime >= Models.Gemma12B.limits.turnTime + 200.seconds)
        assertEquals(Models.GemmaE2BCpu.limits, Tuning(contextTokens = 8192).apply(Models.GemmaE2BCpu).limits)
    }

    @Test fun 範囲外の値は断る() {
        listOf({ Sampling(topK = 0) }, { Sampling(topP = 0.0) }, { Sampling(temperature = -0.1) }).forEach { assertFailsWith<IllegalArgumentException> { it() } }
        assertFailsWith<IllegalArgumentException> { Tuning(instructions = "あ".repeat(301)) }
    }

    @Test fun じっくりとWebは上限と時間を延ばす() {
        val plain = Tuning().apply(Models.Gemma12B).limits
        assertEquals(Limits.Gemma12B, plain)
        val deep = Tuning(deep = true).apply(Models.Gemma12B).limits
        assertEquals(1024, deep.thinkingTokens); assertEquals(2, deep.reviews); assertTrue(deep.turnTime > plain.turnTime)
        assertEquals(0, Tuning(reviews = 3).apply(Models.Gemma12B).limits.reviews, "じっくりでなければ見直さない")
        val web = Tuning(web = true, contextTokens = 8192).apply(Models.Gemma12B).limits
        assertEquals(6, web.modelCalls); assertEquals(2600, web.longResultChars); assertTrue(web.turnTime > plain.turnTime)
    }
}

package com.mobilellm.models

import com.mobilellm.core.EngineKind
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream

/** 会話用のモデルかを判断するのに要る項目。Hugging Face の一覧からも、ファイルの先頭からも作る。 */
data class GgufMeta(val architecture: String?, val contextLength: Long?, val template: String?, val topK: Int? = null)

/**
 * GGUF 形式の先頭にある説明を読む。形式は ggml の docs/gguf.md による。
 * 語の一覧も先頭にあるので、LiteRT-LM の形式より長く読む必要がある。
 */
object GgufFile {
    /** 説明がこれより長いファイルは扱わない。Gemma 4 で約16MB。 */
    const val HEAD = 1 shl 25

    private val AIDS = Regex("(?i)(^|/)(mmproj|mtp|imatrix|draft)([-_.]|[^/]*/)")
    private val PART = Regex("(?i)-\\d{5}-of-\\d{5}\\.gguf$")

    /** 画像を読む部品や、分割されたファイルでなく、それだけで動く名前か。 */
    fun standsAlone(path: String) = path.endsWith(".gguf", ignoreCase = true) && !AIDS.containsMatchIn(path) && !PART.containsMatchIn(path)

    fun looksLike(head: ByteArray) = head.size >= 4 && head.decodeToString(0, 4) == "GGUF"

    fun info(m: GgufMeta): ModelInfo {
        val t = m.template
        if (m.architecture == "clip") throw UnusableModel("画像を読むための部品です。会話用の本体のファイルを選んでください。")
        if (t.isNullOrBlank()) throw UnusableModel("会話の書き方の決まりが入っていないファイルです。会話用（instruct、it など）のモデルを選んでください。")
        return ModelInfo(
            m.contextLength?.takeIf { it > 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt(), gpu = false, cpu = true, images = false, mtp = false,
            thinking = listOf("enable_thinking", "<think>", "reasoning_content").any { it in t }, tools = Regex("\\btools\\b").containsMatchIn(t), gemma4 = false,
            topK = m.topK?.takeIf { it > 0 } ?: if (m.architecture == "gemma4") 64 else null, engine = EngineKind.LlamaCpp,
        )
    }

    fun read(source: InputStream): ModelInfo = info(try { parse(source) } catch (e: EOFException) { throw broken() } catch (e: IllegalArgumentException) { throw broken() })

    private fun broken() = UnusableModel("ファイルの先頭を読み取れません。壊れているか、新しい形式です。")

    private fun parse(source: InputStream): GgufMeta {
        val d = DataInputStream(source)
        fun int() = Integer.reverseBytes(d.readInt())
        fun long() = java.lang.Long.reverseBytes(d.readLong())
        fun skip(n: Long) { require(n >= 0); d.skipNBytes(n) }
        fun text(): String { val n = long(); require(n in 0..4_000_000); return ByteArray(n.toInt()).also(d::readFully).decodeToString() }
        fun size(type: Int) = when (type) { 0, 1, 7 -> 1L; 2, 3 -> 2L; 4, 5, 6 -> 4L; 10, 11, 12 -> 8L; else -> throw IllegalArgumentException() }
        /** 数なら Long、文字列なら String、それ以外は読み飛ばして null。 */
        fun value(type: Int, depth: Int = 0): Any? = when (type) {
            4, 5 -> int().toLong(); 10, 11 -> long(); 8 -> text()
            9 -> {
                require(depth < 3); val of = int(); val n = long(); require(n in 0..10_000_000)
                if (of == 8) repeat(n.toInt()) { skip(long()) } else if (of == 9) repeat(n.toInt()) { value(9, depth + 1) } else skip(n * size(of))
                null
            }
            else -> { skip(size(type)); null }
        }
        require(int() == 0x46554747); val version = int()
        if (version !in 2..3) throw UnusableModel("対応していない版の GGUF です（$version）。")
        long(); val count = long(); require(count in 0..100_000)
        val found = HashMap<String, Any?>()
        repeat(count.toInt()) { val key = text(); val v = value(int()); if (v != null) found[key] = v }
        if ((found["split.count"] as? Long ?: 0) > 1) throw UnusableModel("いくつかに分けられたファイルです。1つにまとまったものを選んでください。")
        val architecture = found["general.architecture"] as? String
        return GgufMeta(architecture, found["$architecture.context_length"] as? Long, found["tokenizer.chat_template"] as? String, (found["general.sampling.top_k"] as? Long)?.toInt())
    }
}

package com.mobilellm.models

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** このアプリでは使えないファイル。[message] は、そのまま利用者に見せる。 */
class UnusableModel(override val message: String) : Exception(message)

/** `.litertlm` の先頭から分かること。 */
data class ModelInfo(
    /** 決まっていなければ null。 */
    val maxTokens: Int?,
    val gpu: Boolean,
    val cpu: Boolean,
    val images: Boolean,
    val mtp: Boolean,
    val thinking: Boolean,
    val tools: Boolean,
    /** Gemma 4 と同じ決まりで、画像に使うトークン数を選べるか。 */
    val gemma4: Boolean,
    /** 配布元が決めた Top-k。 */
    val topK: Int?,
)

/**
 * `.litertlm` の先頭を読み、使えるファイルかを確かめる。大きなファイルを取る前に、先頭の [HEAD] バイトだけで判断できる。
 * 形式は LiteRT-LM の schema/core/litertlm_header_schema.fbs と runtime/proto/llm_metadata.proto による。
 */
object LiteRtFile {
    const val HEAD = 1 shl 19

    /** このアプリに組み込んだ LiteRT-LM の版。 */
    val RUNTIME = listOf(0, 21, 0)

    private const val METADATA = 5
    private val MODELS = setOf(3, 7)

    fun read(head: ByteArray): ModelInfo {
        val start = head.decodeToString(0, minOf(8, head.size))
        if (start != "LITERTLM") throw UnusableModel(when {
            start.startsWith("GGUF") -> "GGUF 形式のファイルです。このアプリで使えるのは、LiteRT-LM 形式（.litertlm）だけです。"
            start.startsWith("PK") -> "zip 形式のファイルです（.task など）。このアプリで使えるのは、LiteRT-LM 形式（.litertlm）だけです。"
            else -> "LiteRT-LM 形式（.litertlm）のファイルではありません。"
        })
        return try { parse(head) } catch (e: IndexOutOfBoundsException) { throw broken() } catch (e: BufferUnderflowException) { throw broken() } catch (e: IllegalArgumentException) { throw broken() }
    }

    private fun broken() = UnusableModel("ファイルの先頭を読み取れません。壊れているか、新しい形式です。")

    private class Section(val type: Int, val begin: Long, val end: Long, val notes: Map<String, String>)

    private fun parse(head: ByteArray): ModelInfo {
        val all = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val end = all.getLong(24)
        require(end in 33..head.size.toLong())
        val sections = Flat(ByteBuffer.wrap(head, 32, end.toInt() - 32).slice().order(ByteOrder.LITTLE_ENDIAN)).sections()
        val models = sections.filter { it.type in MODELS }.map { it.notes["model_type"].orEmpty().lowercase().removePrefix("tf_lite_") to it.notes["backend_constraint"].orEmpty().lowercase() }
        val kinds = models.map { it.first }.toSet()
        val meta = sections.firstOrNull { it.type == METADATA }
        if ("artisan_text_decoder" in kinds) throw UnusableModel("ブラウザーや別の方式に向けたファイルです。同じモデルの、名前に「web」や「-gpu」が付かないファイルを選んでください。")
        if (meta == null || "prefill_decode" !in kinds) throw UnusableModel("会話用のモデルではありません（音声や検索などのモデル）。")
        if ("aux" in kinds) throw UnusableModel("特定の機種の NPU 専用のファイルです。このアプリでは使えません。")
        require(meta.begin >= 0 && meta.begin <= meta.end && meta.end <= head.size)
        val info = metadata(head.copyOfRange(meta.begin.toInt(), meta.end.toInt()))
        if (info.needs != null && newer(info.needs)) throw UnusableModel("新しい LiteRT-LM（${info.needs} 以降）が必要なファイルです。このアプリの版では使えません。")
        val limits = models.first { it.first == "prefill_decode" }.second.split(',').filter { it.isNotBlank() }.map { it.trim() }
        val gpu = limits.isEmpty() || "gpu" in limits; val cpu = limits.isEmpty() || "cpu" in limits
        if (!gpu && !cpu) throw UnusableModel("GPU でも CPU でも動かないファイルです（${limits.joinToString()} 専用）。")
        return ModelInfo(info.maxTokens?.takeIf { it > 0 }, gpu, cpu, "vision_encoder" in kinds, "mtp_drafter" in kinds,
            info.thinking, info.tools ?: (info.family in CALLS_TOOLS), info.family == GEMMA4, info.topK?.takeIf { it > 0 })
    }

    private fun newer(version: String): Boolean {
        val v = version.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in RUNTIME.indices) { val d = (v.getOrNull(i) ?: 0) - RUNTIME[i]; if (d != 0) return d > 0 }
        return false
    }

    /** FlatBuffers のうち、ここで要る分だけを読む。 */
    private class Flat(private val b: ByteBuffer) {
        private fun u16(at: Int) = b.getShort(at).toInt() and 0xffff
        private fun follow(at: Int) = at + b.getInt(at)

        /** 表の [index] 番目の欄の位置。なければ 0。 */
        private fun field(table: Int, index: Int): Int {
            val shape = table - b.getInt(table)
            val at = 4 + 2 * index
            return if (at < u16(shape)) u16(shape + at).let { if (it == 0) 0 else table + it } else 0
        }
        private fun string(at: Int): String { val s = follow(at); val n = b.getInt(s); require(n in 0..100_000); return ByteArray(n) { b.get(s + 4 + it) }.decodeToString() }
        private fun list(at: Int): List<Int> { val v = follow(at); val n = b.getInt(v); require(n in 0..10_000); return List(n) { follow(v + 4 + 4 * it) } }

        fun sections(): List<Section> {
            val all = field(follow(0), 1); require(all != 0)
            return list(field(follow(all), 0)).map { s ->
                val notes = field(s, 0).let { if (it == 0) emptyList() else list(it) }.mapNotNull { n ->
                    val kind = field(n, 1); if (kind == 0 || b.get(kind).toInt() != STRING) return@mapNotNull null
                    string(field(n, 0)) to string(field(follow(field(n, 2)), 0))
                }.toMap()
                fun long(i: Int) = field(s, i).let { if (it == 0) 0L else b.getLong(it) }
                Section(field(s, 3).let { if (it == 0) 0 else b.get(it).toInt() }, long(1), long(2), notes)
            }
        }
        private companion object { const val STRING = 9 }
    }

    private class Meta(val maxTokens: Int?, val topK: Int?, val family: Int?, val thinking: Boolean, val tools: Boolean?, val needs: String?)

    private fun metadata(bytes: ByteArray): Meta {
        var max: Int? = null; var topK: Int? = null; var family: Int? = null; var thinking: Boolean? = null; var thought = false; var tools: Boolean? = null; var needs: String? = null
        for ((n, v) in fields(bytes)) when (n) {
            4 -> topK = fields(v as ByteArray).firstOrNull { it.first == 2 }?.second as? Int
            5 -> max = v as Int
            6 -> family = fields(v as ByteArray).firstOrNull()?.first
            8 -> if (fields(v as ByteArray).any { (k, x) -> k == 1 && (x as ByteArray).decodeToString() == "thought" }) thought = true
            11 -> thinking = v == 1
            12 -> tools = v == 1
            14 -> needs = (v as ByteArray).decodeToString()
        }
        return Meta(max, topK, family, thinking ?: thought, tools, needs)
    }

    /** Protocol Buffers の欄を順に返す。値は、数なら Int、それ以外は ByteArray。 */
    private fun fields(b: ByteArray): List<Pair<Int, Any>> {
        var at = 0
        fun number(): Long { var r = 0L; var s = 0; while (true) { val c = b[at++].toInt(); r = r or ((c and 127).toLong() shl s); if (c >= 0) return r; s += 7; require(s < 70) } }
        fun take(n: Int): ByteArray { require(n >= 0 && n <= b.size - at); return b.copyOfRange(at, at + n).also { at += n } }
        return buildList {
            while (at < b.size) {
                val key = number().toInt()
                add((key ushr 3) to when (key and 7) { 0 -> number().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(); 1 -> take(8); 2 -> take(number().toInt()); 5 -> take(4); else -> throw IllegalArgumentException() })
            }
        }
    }

    private const val GEMMA4 = 8

    /** ツールの呼び出し方が決まっている系統。FunctionGemma、Qwen 3、Qwen 2.5、Gemma 4、Qwen 4。 */
    private val CALLS_TOOLS = setOf(3, 5, 7, GEMMA4, 14)
}

package com.mobilellm.models

import com.mobilellm.core.Compute
import com.mobilellm.core.Models
import com.mobilellm.core.Tuning
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/** 試験用の `.litertlm` の先頭を作る。 */
internal object Fake {
    private fun varint(n: Int): ByteArray { val o = ByteArrayOutputStream(); var v = n; while (v > 127) { o.write(v and 127 or 128); v = v ushr 7 }; o.write(v); return o.toByteArray() }
    private fun num(field: Int, v: Int) = varint(field shl 3) + varint(v)
    private fun bin(field: Int, v: ByteArray) = varint(field shl 3 or 2) + varint(v.size) + v

    fun metadata(max: Int? = 4096, family: Int = 5, thought: Boolean = true, tools: Boolean? = null, needs: String? = null, topK: Int? = 20) =
        (topK?.let { bin(4, num(1, 2) + num(2, it)) } ?: ByteArray(0)) + (max?.let { num(5, it) } ?: ByteArray(0)) + bin(6, bin(family, ByteArray(0))) +
            (if (thought) bin(8, bin(1, "thought".toByteArray())) else ByteArray(0)) + (tools?.let { num(12, if (it) 1 else 0) } ?: ByteArray(0)) + (needs?.let { bin(14, it.toByteArray()) } ?: ByteArray(0))

    /** 前から順に置き、後ろの部品を指す FlatBuffers。[kinds] は種類と、使える実行先。 */
    fun file(vararg kinds: Pair<String, String?>, meta: ByteArray? = metadata(), tail: Int = 0): ByteArray {
        val b = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN); b.position(4)
        fun point(at: Int) { b.putInt(at, b.position() - at) }
        fun string(s: String) { val x = s.toByteArray(); b.putInt(x.size); b.put(x); b.put(0); while (b.position() % 4 != 0) b.put(0) }
        /** 欄の大きさを並べて表を置き、欄の位置を返す。 */
        fun table(vararg sizes: Int): List<Int> {
            val shape = b.position(); val offsets = sizes.runningFold(4) { a, n -> a + n }
            b.putShort((4 + 2 * sizes.size).toShort()); b.putShort(offsets.last().toShort()); sizes.indices.forEach { b.putShort((if (sizes[it] == 0) 0 else offsets[it]).toShort()) }
            while (b.position() % 4 != 0) b.put(0)
            val t = b.position(); b.putInt(t - shape); b.position(t + offsets.last()); while (b.position() % 4 != 0) b.put(0)
            return offsets.map { t + it }
        }
        /** 表は、形を先に置くので、指す先は形の後ろになる。 */
        fun link(at: Int, make: () -> List<Int>): List<Int> { val f = make(); b.putInt(at, f[0] - 4 - at); return f }
        val root = link(0) { table(0, 4) }
        val all = link(root[1]) { table(4) }
        val sections = listOfNotNull(meta?.let { 5 to emptyList<Pair<String, String>>() }) + kinds.map { (k, on) -> 3 to listOfNotNull("model_type" to k, on?.let { "backend_constraint" to it }) }
        point(all[0]); val list = b.position(); b.putInt(sections.size); repeat(sections.size) { b.putInt(0) }
        sections.forEachIndexed { i, (type, notes) ->
            val s = link(list + 4 + 4 * i) { table(if (notes.isEmpty()) 0 else 4, 8, 8, 1) }
            b.put(s[3], type.toByte()); b.putLong(s[1], 16384); b.putLong(s[2], 16384L + (meta?.size ?: 0))
            if (notes.isNotEmpty()) {
                point(s[0]); val l = b.position(); b.putInt(notes.size); repeat(notes.size) { b.putInt(0) }
                notes.forEachIndexed { j, (k, v) ->
                    val n = link(l + 4 + 4 * j) { table(4, 1, 4) }
                    point(n[0]); string(k); b.put(n[1], 9)
                    val x = link(n[2]) { table(4) }; point(x[0]); string(v)
                }
            }
        }
        val header = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).put("LITERTLM".toByteArray()).putInt(1).putInt(9).putInt(0).putInt(0).putLong(32L + b.position()).array()
        return (header + b.array().copyOf(b.position())).copyOf(16384) + (meta ?: ByteArray(0)) + ByteArray(tail) { it.toByte() }
    }
    fun chat(meta: ByteArray = metadata(), tail: Int = 0) = file("tf_lite_prefill_decode" to null, meta = meta, tail = tail)
}

class ImportTest {
    private val dir: File = kotlin.io.path.createTempDirectory("models").toFile()
    private var free = 10_000_000_000L
    private val store = ModelStore(dir, { free })
    private val list = File(dir, "own.json")
    @AfterTest fun clean() { dir.deleteRecursively() }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun refused(b: ByteArray) = assertFailsWith<UnusableModel> { LiteRtFile.read(b) }.message

    @Test fun 先頭から対応している機能を読む() {
        val i = LiteRtFile.read(Fake.chat())
        assertEquals(ModelInfo(4096, gpu = true, cpu = true, images = false, mtp = false, thinking = true, tools = true, gemma4 = false, topK = 20), i)
        val g = LiteRtFile.read(Fake.file("TF_LITE_PREFILL_DECODE" to "gpu", "tf_lite_vision_encoder" to null, "tf_lite_mtp_drafter" to null, meta = Fake.metadata(null, 8, topK = null)))
        assertEquals(ModelInfo(null, gpu = true, cpu = false, images = true, mtp = true, thinking = true, tools = true, gemma4 = true, topK = null), g)
        assertFalse(LiteRtFile.read(Fake.chat(Fake.metadata(family = 1))).tools, "呼び出し方の決まっていない系統には、ツールを渡さない")
        assertTrue(LiteRtFile.read(Fake.chat(Fake.metadata(family = 1, tools = true))).tools)
    }

    @Test fun 使えないファイルは理由を付けて断る() {
        assertTrue("GGUF" in refused("GGUF....".toByteArray()))
        assertTrue("zip" in refused("PK\u0003\u0004....".toByteArray()))
        assertTrue(".litertlm" in refused(ByteArray(0)))
        assertTrue("ブラウザー" in refused(Fake.file("tf_lite_artisan_text_decoder" to "gpu_artisan")))
        assertTrue("NPU" in refused(Fake.file("tf_lite_prefill_decode" to null, "tf_lite_aux" to null)))
        assertTrue("npu 専用" in refused(Fake.file("tf_lite_prefill_decode" to "npu")))
        assertTrue("会話用" in refused(Fake.file("tf_lite_text_encoder" to null)))
        assertTrue("会話用" in refused(Fake.file("tf_lite_prefill_decode" to null, meta = null)))
        assertTrue("0.22" in refused(Fake.chat(Fake.metadata(needs = "0.22.0"))))
        LiteRtFile.read(Fake.chat(Fake.metadata(needs = "0.21.0"))); LiteRtFile.read(Fake.chat(Fake.metadata(needs = "0.9.12")))
    }

    @Test fun 壊れた先頭でも落ちない() {
        val good = Fake.file("tf_lite_prefill_decode" to "gpu,cpu", "tf_lite_vision_encoder" to null)
        for (n in listOf(8, 31, 40, 100, 300, 16384, 16390)) assertFailsWith<UnusableModel>("$n") { LiteRtFile.read(good.copyOf(n)) }
        val r = kotlin.random.Random(1)
        repeat(20_000) {
            val b = good.copyOf(); repeat(r.nextInt(1, 6)) { b[8 + r.nextInt(if (r.nextBoolean()) 700 else b.size - 8)] = r.nextInt().toByte() }
            try { LiteRtFile.read(b) } catch (e: UnusableModel) { }
        }
    }

    @Test fun 手元のファイルを写して使えるようにする() = runBlocking {
        val body = Fake.chat(tail = 3_000_000); val phases = mutableSetOf<Progress.Phase>()
        val got = store.receive(ByteArrayInputStream(body), body.size.toLong()) { phases += it.phase }
        assertEquals(sha(body), got.sha256); assertEquals(setOf(Progress.Phase.Copying), phases)
        val e = ModelRegistry(list).add(ModelRegistry.entry("Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm", got.bytes, got.sha256, got.info))
        store.adopt(got, e)
        assertEquals(FileStatus.Installed, store.status(e)); assertContentEquals(body, store.file(e).readBytes())
        assertEquals("Qwen3-1.7B_wi4b32", e.spec.label); assertEquals(20, e.spec.topK); assertTrue(e.spec.tools && e.spec.thinking && !e.spec.seesImages)
        assertFalse(File(dir, "import.part").exists())
    }

    @Test fun 写せないときは何も残さない() = runBlocking {
        val body = Fake.chat(tail = 2_000_000)
        assertFailsWith<UnusableModel> { store.receive(ByteArrayInputStream("GGUF".toByteArray() + ByteArray(1000)), 1004) }
        assertFailsWith<DownloadException.Corrupt> { store.receive(ByteArrayInputStream(body.copyOf(1_000_000)), body.size.toLong()) }
        assertFailsWith<CancellationException> { store.receive(ByteArrayInputStream(body), body.size.toLong()) { if (it.done > 600_000) throw CancellationException() } }
        assertFailsWith<java.io.IOException> { store.receive(object : InputStream() { var n = 0; override fun read(): Int = if (n < 600_000) body[n++].toInt() and 255 else throw java.io.IOException("外れた") }, 0) }
        free = 1_000_000_000
        assertFailsWith<DownloadException.NoSpace> { store.receive(ByteArrayInputStream(body), body.size.toLong()) }
        assertEquals(emptyList(), dir.list()!!.toList())
    }

    @Test fun 一覧は残り同じものは二重にしない() {
        val body = Fake.chat(); val a = ModelRegistry(list); val info = LiteRtFile.read(body)
        val e = a.add(ModelRegistry.entry("dir/モデル 1.litertlm", 5, sha(body), info, "o/n", "a".repeat(40), "mit"))
        assertEquals(e, a.add(ModelRegistry.entry("別名.litertlm", 5, sha(body), info)))
        assertEquals("https://huggingface.co/o/n/resolve/${"a".repeat(40)}/dir/%E3%83%A2%E3%83%87%E3%83%AB%201.litertlm", e.url)
        assertEquals(a.entries.value, ModelRegistry(list).entries.value)
        a.change(e.spec.id, OwnSettings("新しい名前", Compute.Cpu, false))
        val again = ModelRegistry(list).find(e.spec.id)!!
        assertEquals("新しい名前", again.spec.label); assertEquals(Compute.Cpu, again.spec.compute); assertFalse(again.spec.tools); assertEquals(e.spec.fileName, again.spec.fileName)
        a.remove(e.spec.id); a.remove(Models.GemmaE2B.id)
        assertEquals(ModelCatalog.entries, ModelRegistry(list).entries.value)
        assertEquals(Models.GemmaE2B.id, a.same(ModelCatalog.entries[1].sha256)?.spec?.id, "初めから載せているファイルを手元から入れても、それと分かる")
        list.writeText("{壊れた"); assertEquals(ModelCatalog.entries, ModelRegistry(list).entries.value)
    }

    @Test fun 短い文脈長では無理をしない() {
        fun of(max: Int?) = ModelRegistry.entry("x", 1000, "f".repeat(64), LiteRtFile.read(Fake.chat(Fake.metadata(max))))
        assertFailsWith<UnusableModel> { of(1280) }
        val s = of(2048).spec; assertFalse(s.tools)
        val tuned = Tuning(contextTokens = 8192, outputTokens = 1024).apply(s)
        assertEquals(2048, tuned.contextTokens); assertEquals(512, tuned.limits.outputTokens)
        assertEquals(8192, Tuning(contextTokens = 8192).apply(of(131071).spec).contextTokens)
        val quiet = Tuning(thinkingTokens = 1024, deep = true).apply(of(4096).spec.copy(thinking = false))
        assertEquals(0, quiet.limits.thinkingTokens); assertEquals(0, quiet.limits.reviews)
        assertEquals(Compute.Cpu, Models.fallback(of(4096).spec)?.compute); assertNull(Models.fallback(Models.fallback(of(4096).spec)!!))
    }

    @Test fun メモリに見合う大きさか() {
        val ram = 16_050_000_000
        assertEquals(listOf(Fit.Fine, Fit.Tight, Fit.Unlikely, Fit.TooBig), listOf(2_480_000_000, 6_880_000_000, 9_000_000_000, 15_500_000_000).map { Fit.of(it, ram) })
    }
}

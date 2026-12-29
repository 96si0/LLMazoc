package com.mobilellm.models

import com.mobilellm.core.Compute
import com.mobilellm.core.EngineKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class GgufTest {
    private fun le(n: Int, put: ByteBuffer.() -> Unit) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN).apply(put).array()
    private fun text(s: String) = s.toByteArray().let { b -> le(8) { putLong(b.size.toLong()) } + b }
    private fun file(vararg pairs: Pair<String, Any>) = ByteArrayOutputStream().apply {
        write("GGUF".toByteArray()); write(le(20) { putInt(3); putLong(0); putLong(pairs.size.toLong()) })
        for ((k, v) in pairs) { write(text(k)); when (v) {
            is String -> { write(le(4) { putInt(8) }); write(text(v)) }
            is Int -> write(le(8) { putInt(4); putInt(v) })
            is List<*> -> { write(le(16) { putInt(9); putInt(8); putLong(v.size.toLong()) }); v.forEach { write(text(it as String)) } }
        } }
    }.toByteArray()

    @Test fun 先頭の説明から使い方を決め_取り込める() = runBlocking {
        val body = file("general.architecture" to "qwen3", "qwen3.context_length" to 32768, "tokenizer.ggml.tokens" to List(500) { "t$it" }, "tokenizer.chat_template" to "{% if tools %}{% endif %}<think>") + ByteArray(900_000)
        val dir = createTempDirectory().toFile(); val store = ModelStore(dir, freeBytes = { Long.MAX_VALUE }); val own = File(dir, "own.json")
        val got = store.receive(body.inputStream(), body.size.toLong())
        val e = ModelRegistry(own).add(ModelRegistry.entry("Qwen3-0.6B-Q8_0.gguf", got.bytes, got.sha256, got.info)); store.adopt(got, e)
        assertEquals(FileStatus.Installed, store.status(e)); assertTrue(e.spec.fileName.endsWith(".gguf"))
        assertEquals(EngineKind.LlamaCpp, e.spec.engine); assertEquals(Compute.Gpu, e.spec.compute); assertTrue(e.spec.cpuFallback); assertTrue(e.spec.tools && e.spec.thinking && !e.spec.seesImages); assertEquals("Qwen3-0.6B-Q8_0", e.spec.label)
        assertEquals(e, ModelRegistry(own).find(e.spec.id), "開き直しても同じ")
        // GPU に対応する前に加えたものも、選び直せる
        own.writeText(own.readText().replace("\"gpu\":true", "\"gpu\":false").replace("\"compute\":\"Gpu\"", "\"compute\":\"Cpu\""))
        ModelRegistry(own).find(e.spec.id)!!.let { assertEquals(Compute.Cpu, it.spec.compute); assertTrue(it.info!!.gpu) }
        // 対応する前に保存した一覧も読める
        own.writeText(own.readText().replace(",\"engine\":\"LlamaCpp\"", "")); assertEquals(EngineKind.LiteRt, ModelRegistry(own).find(e.spec.id)!!.spec.engine)
        dir.deleteRecursively(); Unit
    }

    @Test fun 単独で動かないファイルは断る() {
        assertFailsWith<UnusableModel> { GgufFile.read(file("general.architecture" to "clip").inputStream()) }
        assertFailsWith<UnusableModel> { GgufFile.read(file("general.architecture" to "llama").inputStream()) }
        assertFailsWith<UnusableModel> { GgufFile.read(file("general.architecture" to "llama", "tokenizer.chat_template" to "x").copyOf(60).inputStream()) }
        val names = listOf("a-Q4_0.gguf", "mmproj-BF16.gguf", "MTP/mtp-a.gguf", "a-00001-of-00002.gguf", "mtp-a.gguf", "a.safetensors", "q/a-it.Q4_K_M.gguf")
        assertEquals(listOf("a-Q4_0.gguf", "q/a-it.Q4_K_M.gguf"), names.filter(GgufFile::standsAlone))
    }
}

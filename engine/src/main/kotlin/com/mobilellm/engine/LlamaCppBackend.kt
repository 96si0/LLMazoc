package com.mobilellm.engine

import com.mobilellm.core.Compute
import com.mobilellm.core.LoadedModel
import com.mobilellm.core.ModelBackend
import com.mobilellm.core.ModelSpec
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * llama.cpp による推論。GGUF 形式を GPU（Vulkan）か CPU で動かす。
 * 配布元の llama-server を別のプロセスとして動かし、アプリだけが触れる場所に置いた UNIX ソケットで話す。
 * ネットワークの口は開かない。エンジンが異常終了しても、アプリは落ちない。
 * [libs] は、アプリに入れた実行ファイルの置き場所。[find] はモデルのファイル名から実際の場所を返す。
 */
class LlamaCppBackend(private val libs: File, private val dir: File, private val find: (String) -> File?) : ModelBackend {
    override suspend fun load(spec: ModelSpec): LoadedModel = withContext(Dispatchers.IO) {
        val model = find(spec.fileName) ?: error("${spec.fileName} が見つかりません")
        dir.mkdirs()
        val socket = File(dir, "llama.sock").apply { delete() }
        val process = ProcessBuilder(
            File(libs, "libllama-server.so").path, "--model", model.path, "--host", socket.path, "--offline",
            "--ctx-size", "${spec.contextTokens}", "--parallel", "1", "--threads", "$WRITING", "--threads-batch", "$READING",
            // 使い終えた会話を別に取っておく機能は、メモリを使うだけなので切る
            "--cache-ram", "0", "--ctx-checkpoints", "4", "--no-ui", "--no-slots", "--prompt-hints", "off",
            // GPU を名指しするので、使えなければ起動に失敗し、CPU の予備に切り替わる
            *(if (spec.compute == Compute.Gpu) arrayOf("--device", "Vulkan0", "--gpu-layers", "all") else arrayOf("--device", "none")),
        ).directory(dir).redirectErrorStream(true).apply { environment()["LD_LIBRARY_PATH"] = libs.path
            // Mali では、この機能を使うと入力の処理が約3分の1の速さになる（llama.cpp の issue 30006）
            environment()["GGML_VK_DISABLE_COOPMAT"] = "1"
        }.start()
        val said = ArrayDeque<String>()
        // 読み続けないと、出力が詰まって止まる。記録には会話の内容を含みうるので、失敗の原因を示す分しか残さない
        thread(name = "llama-log", isDaemon = true) {
            runCatching { process.inputStream.bufferedReader().forEachLine { l -> synchronized(said) { if (said.size == KEPT) said.removeFirst(); said += l } } }
        }
        val talk = LlamaServer({ LocalWire(socket) }, spec.contextTokens)
        fun stop() {
            process.destroy()
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
            socket.delete()
        }
        try {
            val begun = TimeSource.Monotonic.markNow()
            while (!(socket.exists() && talk.healthy())) {
                check(process.isAlive) { "llama.cpp が起動できません: " + synchronized(said) { said.filter { "error" in it.lowercase() }.ifEmpty { said }.takeLast(4).joinToString(" / ") } }
                check(begun.elapsedNow() < LOADING) { "llama.cpp の読み込みが終わりません" }
                delay(200)
            }
            synchronized(said) { said.clear() }
        } catch (e: Throwable) { stop(); throw e }
        object : LoadedModel {
            override suspend fun open(seed: com.mobilellm.core.ConversationSeed) = talk.open(spec, seed)
            override suspend fun close() = withContext(Dispatchers.IO) { stop() }
        }
    }

    private companion object {
        /** Find X9 で比べた結果。書くのは4、読むのは8が最も速かった。 */
        const val WRITING = 4
        const val READING = 8
        const val KEPT = 60
        val LOADING = 5.minutes
    }
}

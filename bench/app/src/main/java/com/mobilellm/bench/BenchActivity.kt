@file:OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)

package com.mobilellm.bench

import android.app.Activity
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import com.google.ai.edge.litertlm.*
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * adb から起動する計測アプリ。1回の起動で「モデル × 実行先」を1組だけ測る。
 * 結果は1件ごとに results/<tag>.jsonl へ追記し、途中で落ちてもそこまでの分が残る。
 */
class BenchActivity : Activity() {
    private lateinit var view: TextView
    private lateinit var out: File

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 冷却待ちで画面が消えていても計測を始められるようにする
        setShowWhenLocked(true); setTurnScreenOn(true)
        view = TextView(this).apply { setPadding(40, 120, 40, 40); textSize = 13f }
        setContentView(ScrollView(this).apply { addView(view) })
        val model = intent.getStringExtra("model")
        if (model == null) {
            say("計測は PC の tools/run_bench.py から開始します。")
            return
        }
        val tag = intent.getStringExtra("tag") ?: "run"
        out = File(getExternalFilesDir("results"), "$tag.jsonl").apply { delete() }
        thread(name = "bench") {
            try {
                run(model)
            } catch (t: Throwable) {
                Log.e(TAG, "failed", t)
                emit("error", JSONObject().put("where", "top").put("message", t.toString()))
            }
            emit("done", state())
        }
    }

    private fun run(modelPath: String) {
        val backendName = intent.getStringExtra("backend") ?: "CPU"
        val phases = (intent.getStringExtra("phases") ?: "speed,quality").split(",")
        val constrained = intent.getBooleanExtra("constrained", false)
        val spec = intent.getBooleanExtra("mtp", false)
        val maxTokens = intent.getIntExtra("max_tokens", 4096)
        val backend = when (backendName) {
            "GPU" -> Backend.GPU()
            "NPU" -> Backend.NPU(applicationInfo.nativeLibraryDir)
            else -> Backend.CPU()
        }
        val specConfig = if (spec) SpeculativeDecodingConfig(SpeculativeDecodingMode.ON) else null
        // Engine と benchmark() はキャッシュの置き場所を共有する
        // 回答ごとの入力トークン数を取るため。NPU の3つの設定は、指定がなければモデル既定のまま
        ExperimentalFlags.enableBenchmark = true
        if (intent.hasExtra("hw")) intent.getBooleanExtra("hw", false).let {
            ExperimentalFlags.useHwMaskingForNpu = it
            ExperimentalFlags.useHwCacheUpdateForNpu = it
            ExperimentalFlags.enableNeonForNpuGreedySampling = it
        }
        val cache = File(cacheDir, "litertlm").apply { mkdirs() }.path
        emit("config", state().put("model", File(modelPath).name).put("backend", backendName)
            .put("mtp", spec).put("constrained", constrained).put("max_tokens", maxTokens)
            .put("soc", android.os.Build.SOC_MODEL).put("device", android.os.Build.MODEL))

        if ("speed" in phases) {
            val prefill = intent.getIntExtra("prefill", 1024)
            val decode = intent.getIntExtra("decode", 256)
            repeat(intent.getIntExtra("runs", 3)) { i ->
                val before = state()
                val r = JSONObject().put("run", i + 1).put("before", before)
                try {
                    val b = benchmark(
                        modelPath, backend, prefillTokens = prefill, decodeTokens = decode,
                        cacheDir = cache, maxNumTokens = maxTokens, speculativeDecodingConfig = specConfig,
                    )
                    r.put("init_s", b.initTimeInSecond).put("ttft_s", b.timeToFirstTokenInSecond)
                        .put("prefill_tokens", b.lastPrefillTokenCount).put("prefill_tps", b.lastPrefillTokensPerSecond)
                        .put("decode_tokens", b.lastDecodeTokenCount).put("decode_tps", b.lastDecodeTokensPerSecond)
                } catch (t: Throwable) {
                    Log.e(TAG, "speed", t); r.put("error", t.toString())
                }
                emit("speed", r.put("after", state()))
                Thread.sleep(intent.getIntExtra("rest_ms", 5000).toLong())
            }
        }
        if ("design" in phases) {
            Engine(EngineConfig(modelPath, backend, maxNumTokens = maxTokens, cacheDir = cache,
                speculativeDecodingConfig = specConfig)).use { it.initialize(); DesignProbe(assets, ::emit).run(it, intent.getBooleanExtra("tool_only", false)) }
        }
        if ("quality" in phases) {
            ExperimentalFlags.enableConversationConstrainedDecoding = constrained
            val cases = JSONObject(assets.open("cases.json").bufferedReader().readText())
            val t0 = System.nanoTime()
            Engine(EngineConfig(modelPath, backend, maxNumTokens = maxTokens, cacheDir = cache,
                speculativeDecodingConfig = specConfig)).use { engine ->
                engine.initialize()
                emit("engine", JSONObject().put("init_s", (System.nanoTime() - t0) / 1e9))
                val tools = cases.getJSONArray("tools").objects().map { tool(StubTool(it.toString())) }
                val kinds = intent.getStringExtra("kinds")?.split(",")
                cases.getJSONArray("cases").objects()
                    .filter { kinds == null || it.getString("kind") in kinds }
                    // 時間を短くするため、ふだんは種類ごとに1つおきに半分だけ解く
                    .groupBy { it.getString("kind") }.values.flatMap { l -> if (intent.getBooleanExtra("full", false)) l else l.filterIndexed { i, _ -> i % 2 == 0 } }
                    .take(intent.getIntExtra("limit", Int.MAX_VALUE))
                    .forEach { runCase(engine, it, tools) }
            }
        }
    }

    private fun runCase(engine: Engine, c: JSONObject, tools: List<ToolProvider>) {
        val isTool = c.getString("kind") == "tool"
        val r = JSONObject().put("id", c.getString("id")).put("kind", c.getString("kind"))
        val t0 = System.nanoTime()
        try {
            val conf = ConversationConfig(
                systemInstruction = Contents.of(c.getString("system")),
                tools = if (isTool) tools else listOf(),
                // topK=1 で常に最も確率の高い語を選ばせ、実行先ごとの差だけを見る
                samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 1.0),
                automaticToolCalling = false,
                maxOutputToken = 160,
                thinkingConfig = ThinkingConfig(enableThinking = false, thinkingTokenBudget = 0),
            )
            engine.createConversation(conf).use { conv ->
                val m = conv.sendMessage(c.getString("prompt"))
                r.put("text", m.toString())
                // 引数の数値は Gson 独自の型なので、org.json に直接渡すと null になる
                r.put("calls", JSONArray(m.toolCalls.map {
                    JSONObject().put("name", it.name).put("args", JSONObject(com.google.gson.Gson().toJson(it.arguments)))
                }))
                val b = conv.getBenchmarkInfo()
                r.put("in_tokens", b.lastPrefillTokenCount).put("out_tokens", b.lastDecodeTokenCount)
                    .put("decode_tps", b.lastDecodeTokensPerSecond)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "case ${c.getString("id")}", t); r.put("error", t.toString())
        }
        emit("case", r.put("sec", (System.nanoTime() - t0) / 1e9))
    }

    /** 端末の状態。peak_rss は CPU 側のみで、GPU・NPU の専用確保分は含まない。 */
    private fun state(): JSONObject {
        val bat = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val pm = getSystemService(PowerManager::class.java)
        val status = File("/proc/self/status").readLines()
        fun kb(k: String) = status.firstOrNull { it.startsWith(k) }?.filter(Char::isDigit)?.toLongOrNull() ?: 0
        return JSONObject()
            .put("battery_c", (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0)
            .put("battery_pct", bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0)
            .put("thermal", pm.currentThermalStatus)
            .put("power_save", pm.isPowerSaveMode)
            .put("rss_mb", kb("VmRSS") / 1024).put("peak_rss_mb", kb("VmHWM") / 1024)
            .put("mem_available_mb", (File("/proc/meminfo").readLines().firstOrNull { it.startsWith("MemAvailable") }
                ?.filter(Char::isDigit)?.toLongOrNull() ?: 0) / 1024)
    }

    private fun emit(type: String, o: JSONObject) {
        val line = o.put("type", type).toString()
        out.appendText(line + "\n")
        Log.i(TAG, line.take(600))
        say(line.take(300))
    }

    private fun say(s: String) = runOnUiThread { view.append(s + "\n\n") }

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

    private class StubTool(val spec: String) : OpenApiTool {
        override fun getToolDescriptionJsonString() = spec
        override fun execute(paramsJsonString: String) = "{}"
    }

    companion object { const val TAG = "LlmBench" }
}

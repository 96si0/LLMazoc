package com.mobilellm.models

import com.mobilellm.core.Compute
import com.mobilellm.core.EngineKind
import com.mobilellm.core.Limits
import com.mobilellm.core.ModelSpec
import com.mobilellm.core.Models
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** モデルのファイル。[revision] はコミットで固定し、差し替えられても中身が変わらないようにする。 */
data class ModelEntry(
    val spec: ModelSpec,
    /** Hugging Face での置き場所。端末のファイルから取り込んだものは空。 */
    val repo: String,
    val revision: String,
    val bytes: Long,
    val sha256: String,
    /** 配布元が書いていなければ空。 */
    val license: String,
    /** 置き場所の中でのファイル名。 */
    val path: String = spec.fileName,
    /** 利用者が加えたものか。 */
    val own: Boolean = false,
    val info: ModelInfo? = null,
) {
    val url get() = "https://huggingface.co/$repo/resolve/$revision/" + path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
    val page get() = "https://huggingface.co/$repo"
    val title get() = if (own) spec.label else "Gemma 4 ${spec.label}"
}

/** 初めから載せているモデル。 */
object ModelCatalog {
    val entries = listOf(
        ModelEntry(
            Models.Gemma12B, "litert-community/gemma-4-12B-it-litert-lm", "605165c0f60f56592983fdf2a4a46af608ff37a0",
            6_883_278_368, "58fd31b778ca2c21c80d634fb34fc5a89d11d563a38dfd3cbf1b40dbf252a8b6", "Apache-2.0",
        ),
        ModelEntry(
            Models.GemmaE2B, "litert-community/gemma-4-E2B-it-litert-lm", "c6a1202a829ddd234650c1adaebfa7215c935c8b",
            2_481_831_936, "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415", "Apache-2.0",
        ),
    )
}

/** 利用者が加えたモデルで、変えられる設定。 */
data class OwnSettings(val label: String, val compute: Compute, val tools: Boolean)

/** 使えるモデルの一覧。初めから載せているものの後に、利用者が加えたものを並べ、[file] に残す。 */
class ModelRegistry(private val file: File) {
    private val _entries = MutableStateFlow(ModelCatalog.entries + load())
    val entries: StateFlow<List<ModelEntry>> = _entries.asStateFlow()

    fun find(id: String?): ModelEntry? = _entries.value.firstOrNull { it.spec.id == id }
    fun spec(id: String?): ModelSpec? = find(id)?.spec

    /** 同じ中身のファイルがすでに一覧にあれば、それを返す。 */
    fun same(sha256: String): ModelEntry? = _entries.value.firstOrNull { it.sha256 == sha256 }

    @Synchronized fun add(entry: ModelEntry): ModelEntry {
        require(entry.own)
        same(entry.sha256)?.let { return it }
        save(_entries.value + entry)
        return entry
    }

    @Synchronized fun change(id: String, to: OwnSettings): ModelEntry? {
        val old = find(id)?.takeIf { it.own } ?: return null
        val new = old.copy(spec = spec(to, old.sha256, old.bytes, old.info ?: return null))
        save(_entries.value.map { if (it.spec.id == id) new else it })
        return new
    }

    @Synchronized fun remove(id: String) = save(_entries.value.filterNot { it.own && it.spec.id == id })

    private fun save(all: List<ModelEntry>) {
        file.parentFile?.mkdirs()
        val next = File(file.path + ".new")
        next.writeText(JsonArray(all.filter { it.own }.map(::write)).toString())
        if (!next.renameTo(file)) { file.delete(); check(next.renameTo(file)) }
        _entries.value = all
    }

    /** 読めない行は飛ばす。 */
    private fun load(): List<ModelEntry> = runCatching { Json.parseToJsonElement(file.readText()).jsonArray }.getOrDefault(JsonArray(emptyList())).mapNotNull { runCatching { read(it.jsonObject) }.getOrNull() }

    private fun write(e: ModelEntry) = buildJsonObject {
        val i = checkNotNull(e.info)
        put("label", e.spec.label); put("compute", e.spec.compute.name); put("useTools", e.spec.tools)
        put("repo", e.repo); put("revision", e.revision); put("bytes", e.bytes); put("sha256", e.sha256); put("license", e.license); put("path", e.path)
        put("info", buildJsonObject {
            put("maxTokens", i.maxTokens ?: 0); put("gpu", i.gpu); put("cpu", i.cpu); put("images", i.images); put("mtp", i.mtp); put("thinking", i.thinking); put("tools", i.tools); put("gemma4", i.gemma4); put("topK", i.topK ?: 0); put("engine", i.engine.name)
        })
    }

    private fun read(o: JsonObject): ModelEntry {
        fun s(k: String) = o.getValue(k).jsonPrimitive.content
        val n = o.getValue("info").jsonObject
        fun b(k: String) = n.getValue(k).jsonPrimitive.boolean
        fun i(k: String) = n.getValue(k).jsonPrimitive.int.takeIf { it > 0 }
        // llama.cpp に対応する前に加えたものには、書いていない
        val engine = n["engine"]?.let { EngineKind.valueOf(it.jsonPrimitive.content) } ?: EngineKind.LiteRt
        // GGUF は、GPU に対応する前に加えたものでも、GPU を選べるようにする
        val info = ModelInfo(i("maxTokens"), b("gpu") || engine == EngineKind.LlamaCpp, b("cpu"), b("images"), b("mtp"), b("thinking"), b("tools"), b("gemma4"), i("topK"), engine)
        val bytes = o.getValue("bytes").jsonPrimitive.long
        return ModelEntry(spec(OwnSettings(s("label"), Compute.valueOf(s("compute")), o.getValue("useTools").jsonPrimitive.boolean), s("sha256"), bytes, info),
            s("repo"), s("revision"), bytes, s("sha256"), s("license"), s("path"), true, info)
    }

    companion object {
        /** これより短いと、指示と返答だけで埋まる。 */
        const val SHORTEST = 2048

        /** ツールの説明まで入れるには、これだけ要る。 */
        private const val FOR_TOOLS = 4096
        const val MAX_LABEL = 28

        /** 新しく加えるモデル。[name] はもとのファイル名。使えないものは [UnusableModel] で断る。 */
        fun entry(name: String, bytes: Long, sha256: String, found: ModelInfo, repo: String = "", revision: String = "", license: String = "", path: String = name): ModelEntry {
            // E2B は、どの配布元のものでも、選び方がぶれないよう1から始める
            val info = if (Regex("(?i)gemma-?4.*e2b").containsMatchIn(name)) found.copy(topK = 1) else found
            if ((info.maxTokens ?: SHORTEST) < SHORTEST) throw UnusableModel("一度に扱える長さが ${info.maxTokens}トークンしかなく、会話に足りません（${SHORTEST}以上が必要です）。")
            val settings = OwnSettings(label(name), if (info.gpu) Compute.Gpu else Compute.Cpu, usesTools(info))
            return ModelEntry(spec(settings, sha256, bytes, info), repo, revision, bytes, sha256, license, path, true, info)
        }

        fun usesTools(info: ModelInfo) = info.tools && (info.maxTokens ?: FOR_TOOLS) >= FOR_TOOLS

        /** 一覧や見出しに収まる長さの名前。 */
        fun label(name: String): String {
            val n = name.substringAfterLast('/').let { f -> EngineKind.of(f)?.let { f.dropLast(it.extension.length) } ?: f }
            return n.replace(Regex("(?i)[-_.](it|instruct|litert|lm|litertlm|multi-prefill-seq|dynamic|ekv\\d+|afp32)(?=[-_.]|$)"), "").ifEmpty { n }.take(MAX_LABEL).trimEnd('-', '_', '.')
        }

        private fun spec(s: OwnSettings, sha256: String, bytes: Long, info: ModelInfo): ModelSpec {
            val gpu = s.compute == Compute.Gpu
            val key = "own-" + sha256.take(16)
            val max = info.maxTokens ?: if (info.gemma4) 8192 else 4096
            return ModelSpec(
                key, s.label, key + info.engine.extension, s.compute, info.mtp && gpu, if (bytes > 3_000_000_000 || !gpu) Limits.Gemma12B else Limits.GemmaE2B,
                contextTokens = minOf(max, 4096), maxContextTokens = minOf(max, if (gpu) 8192 else 4096),
                topK = info.topK?.coerceAtMost(com.mobilellm.core.Sampling.MAX_TOP_K) ?: com.mobilellm.core.Sampling.RECOMMENDED_TOP_K,
                imageTokens = if (info.gemma4) com.mobilellm.core.IMAGE_TOKENS else 0, seesImages = info.images, tools = s.tools, thinking = info.thinking,
                cpuFallback = gpu && info.cpu && bytes < 4_000_000_000, engine = info.engine,
            )
        }
    }
}

/** 端末のメモリ全体に対して、無理のない大きさか。 */
enum class Fit {
    Fine, Tight, Unlikely, TooBig;

    companion object {
        /** Find X9（16GB）で、6.88GB の 12B は空きが約1GBになった。 */
        fun of(bytes: Long, memory: Long) = (bytes.toDouble() / memory).let { if (it < 0.36) Fine else if (it < 0.5) Tight else if (it < 0.85) Unlikely else TooBig }
    }
}

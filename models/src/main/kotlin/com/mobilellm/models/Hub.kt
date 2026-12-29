package com.mobilellm.models

import com.mobilellm.core.EngineKind
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** 決めた接続先とだけ通信する。[token] は、利用者の Hugging Face のアクセストークン。 */
internal class Fetch(private val allowed: (URL) -> Boolean, private val token: () -> String?) {
    /** 転送先の URL には期限があるので、毎回もとの URL からたどる。 */
    fun open(first: URL, range: String?, connect: (URL) -> HttpURLConnection): HttpURLConnection {
        var url = first
        repeat(MAX_REDIRECTS) {
            if (!allowed(url)) throw DownloadException.Refused("許可していない接続先 ${url.host}")
            val c = connect(url)
            c.instanceFollowRedirects = false
            c.connectTimeout = TIMEOUT
            c.readTimeout = TIMEOUT
            // 標準の User-Agent には端末の機種名が入るので、置き換える
            c.setRequestProperty("User-Agent", "model-downloader")
            c.setRequestProperty("Accept-Encoding", "identity")
            // 転送先は別のサーバーなので、トークンは配布元にだけ送る
            if (url.host == HOST && url.protocol == "https") token()?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            if (range != null) c.setRequestProperty("Range", range)
            val code = try { c.responseCode } catch (e: IOException) { c.disconnect(); throw e }
            when (code) {
                200, 206 -> return c
                301, 302, 303, 307, 308 -> {
                    val next = c.getHeaderField("Location")
                    c.disconnect()
                    url = url.toURI().resolve(next ?: throw DownloadException.Refused("転送先がない")).toURL()
                }
                else -> {
                    c.disconnect()
                    if (code == 408 || code == 429 || code >= 500) throw DownloadException.Interrupted("応答 $code")
                    if (code == 401 || code == 403) throw DownloadException.Locked()
                    throw DownloadException.Refused("応答 $code")
                }
            }
        }
        throw DownloadException.Refused("転送が多すぎる")
    }

    companion object {
        const val HOST = "huggingface.co"
        private const val TIMEOUT = 30_000
        private const val MAX_REDIRECTS = 6

        fun isTrusted(url: URL) = url.protocol == "https" && (url.host == HOST || url.host.endsWith(".$HOST") || url.host.endsWith(".hf.co"))
    }
}

/** 探して見つかった配布元。 */
data class HubRepo(val id: String, val downloads: Long, val license: String, val gated: Boolean)

/** 配布元にあるファイルの1つ。 */
data class HubFile(val repo: String, val revision: String, val path: String, val bytes: Long, val sha256: String, val license: String,
    /** GGUF なら、一覧に載っている説明。 */
    val gguf: GgufMeta? = null)

/** 配布元の中身。[files] は、使える形式のものだけ。[others] は、使えない形式で置いてあるものの種類。 */
data class HubListing(val id: String, val gated: Boolean, val license: String, val files: List<HubFile>, val others: List<String>)

/** Hugging Face で、モデルを探して調べる。送るのは、探す語と配布元の名前だけ。 */
class Hub(token: () -> String? = { null }, allowed: (URL) -> Boolean = Fetch::isTrusted, private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }) {
    private val fetch = Fetch(allowed, token)

    suspend fun search(words: String, engine: EngineKind = EngineKind.LiteRt): List<HubRepo> {
        val found = json("https://${Fetch.HOST}/api/models?search=${enc(words)}&filter=${if (engine == EngineKind.LiteRt) "litert-lm" else "gguf"}&sort=downloads&direction=-1&limit=30") as? JsonArray ?: throw odd()
        return found.mapNotNull { m -> (m as? JsonObject)?.let { HubRepo(it.text("id") ?: return@let null, (it["downloads"] as? JsonPrimitive)?.longOrNull ?: 0, license(it), gated(it)) } }
    }

    suspend fun list(repo: String): HubListing {
        require(NAME.matches(repo))
        val o = json("https://${Fetch.HOST}/api/models/$repo?blobs=true") as? JsonObject ?: throw odd()
        val id = o.text("id")?.takeIf(NAME::matches) ?: throw odd()
        val revision = o.text("sha")?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: throw odd()
        val files = (o["siblings"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val gguf = (o["gguf"] as? JsonObject).let { g -> GgufMeta(g?.text("architecture"), (g?.get("context_length") as? JsonPrimitive)?.longOrNull, g?.text("chat_template")) }
        val names = files.mapNotNull { it.text("rfilename") }
        return HubListing(id, gated(o), license(o), files.mapNotNull { f ->
            val name = f.text("rfilename")?.takeIf { it.endsWith(EngineKind.LiteRt.extension) || GgufFile.standsAlone(it) } ?: return@mapNotNull null
            val sha = (f["lfs"] as? JsonObject)?.text("sha256")?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return@mapNotNull null
            HubFile(id, revision, name, (f["size"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null, sha, license(o), if (EngineKind.of(name) == EngineKind.LlamaCpp) gguf else null)
        }, listOf(".safetensors", ".task", ".tflite", ".onnx").filter { x -> names.any { it.endsWith(x) } })
    }

    /** ファイルの先頭だけを読み、使えるかを調べる。使えなければ [UnusableModel]。 */
    suspend fun inspect(file: HubFile): ModelEntry {
        // GGUF の説明は長く、一覧にも載っているので、ファイルは読まない
        file.gguf?.let { return ModelRegistry.entry(file.path, file.bytes, file.sha256, GgufFile.info(it), file.repo, file.revision, file.license, file.path) }
        val head = bytes(ModelEntry(PLACE, file.repo, file.revision, file.bytes, file.sha256, "", file.path).url, "bytes=0-${LiteRtFile.HEAD - 1}", LiteRtFile.HEAD, cut = true)
        return ModelRegistry.entry(file.path, file.bytes, file.sha256, LiteRtFile.read(head), file.repo, file.revision, file.license, file.path)
    }

    private suspend fun json(url: String): JsonElement = try { Json.parseToJsonElement(bytes(url, null, MAX_JSON, cut = false).decodeToString()) } catch (e: IllegalArgumentException) { throw odd() }
    private fun odd() = DownloadException.Refused("応答を読めない")

    private suspend fun bytes(url: String, range: String?, most: Int, cut: Boolean): ByteArray = runInterruptible(Dispatchers.IO) {
        val c = try { fetch.open(URI(url).toURL(), range, connect) } catch (e: DownloadException) { throw e } catch (e: IOException) { throw DownloadException.Interrupted("接続できませんでした", e) }
        try {
            val b = c.inputStream.use { it.readNBytes(most + 1) }
            if (b.size > most) { if (cut) b.copyOf(most) else throw odd() } else b
        } catch (e: DownloadException) { throw e } catch (e: IOException) { throw DownloadException.Interrupted("途中で切れました", e) } finally { c.disconnect() }
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun gated(o: JsonObject) = o.text("gated").let { it != null && it != "false" }
    private fun license(o: JsonObject): String {
        (o["cardData"] as? JsonObject)?.text("license")?.let { return it.take(60) }
        return (o["tags"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.firstOrNull { it.startsWith("license:") }?.removePrefix("license:")?.take(60).orEmpty()
    }

    companion object {
        private const val MAX_JSON = 4_000_000
        private val NAME = Regex("[A-Za-z0-9][\\w.-]{0,95}/[\\w.-]{1,96}")
        private val PLACE = com.mobilellm.core.Models.GemmaE2B
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        /** 入力が配布元の名前か、そのページの URL なら、名前を取り出す。探す語なら null。 */
        fun repo(input: String): String? {
            val t = input.trim()
            val path = Regex("(?:https?://)?(?:www\\.)?(?:huggingface\\.co|hf\\.co)/(.+)").matchEntire(t)?.groupValues?.get(1)
            val name = (path ?: t).substringBefore('?').substringBefore('#').split('/').filter { it.isNotEmpty() }
            if (path == null && name.size != 2 || name.size < 2) return null
            return "${name[0]}/${name[1]}".takeIf { NAME.matches(it) && name[0] !in setOf("datasets", "spaces", "api", "docs") }
        }
    }
}

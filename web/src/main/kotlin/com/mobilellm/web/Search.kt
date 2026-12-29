package com.mobilellm.web

import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class Hit(val title: String, val url: String, val text: String)

fun interface Search {
    suspend fun find(query: String): List<Hit>
}

/**
 * 選べる検索サービス。[key] は API キーの要否、[site] は送り先として利用者に示す名前。
 * 料金や条件は変わるので、画面には書かず、取得先だけを示す。
 */
enum class Provider(val label: String, val key: Key, val site: String) {
    Exa("Exa", Key.Optional, "exa.ai"),
    Parallel("Parallel", Key.Optional, "parallel.ai"),
    Tavily("Tavily", Key.Optional, "tavily.com"),
    Brave("Brave Search", Key.Required, "brave.com/search/api"),
    Serper("Serper（Google の検索結果）", Key.Required, "serper.dev"),
    You("You.com", Key.Required, "you.com/platform"),
    SearXNG("SearXNG（自分で用意したサーバー）", Key.Address, "docs.searxng.org"),
    Wikipedia("Wikipedia だけ", Key.None, "ja.wikipedia.org");

    enum class Key { None, Optional, Required, Address }

    /** [key] は、キーか、[Key.Address] ならサーバーの URL。 */
    fun open(http: Http, key: () -> String?): Search = when (this) {
        Exa -> Exa(http, key = key)
        Parallel -> Parallel(http, key = key)
        Tavily -> Tavily(http, key = key)
        Brave -> Brave(http, key = key)
        Serper -> Serper(http, key = key)
        You -> You(http, key = key)
        SearXNG -> SearXNG(http, address = key)
        Wikipedia -> Wikipedia(http)
    }
}

/** 応答の番号を、利用者に伝わる理由に直す。 */
private fun Response.check(name: String, limits: Set<Int> = setOf(429)): Response = when (code) {
    200 -> this
    401, 403 -> throw WebException("$name の API キーが正しくないか、使えません")
    402 -> throw WebException("$name の利用枠を使い切りました")
    in limits -> throw WebException("$name の利用回数の上限に達しました")
    else -> throw WebException("$name が応答しませんでした（$code）")
}

private fun (() -> String?).need(name: String) = this() ?: throw WebException("$name の API キーが設定されていません")

/** MCP のサーバーにあるツールを1回だけ呼ぶ。応答は JSON そのものか、`data:` で始まる行で届く。 */
private suspend fun Http.mcp(name: String, url: String, tool: String, args: JsonObject, headers: Map<String, String>): JsonObject {
    val body = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
        put("params", buildJsonObject { put("name", tool); put("arguments", args) })
    }
    val r = postJson(url, body.toString(), headers + ("Accept" to "application/json, text/event-stream")).check(name)
    val text = r.body.decodeToString()
    val root = try {
        val json = if (text.trimStart().startsWith("{")) text else text.lineSequence().last { it.startsWith("data:") }.removePrefix("data:")
        Json.parseToJsonElement(json).jsonObject
    } catch (e: Exception) { throw WebException("検索の応答を読めませんでした", e) }
    val result = root["result"] as? JsonObject
    val said = result?.said().orEmpty() + (root["error"] as? JsonObject)?.text("message").orEmpty()
    if (result == null || (result["isError"] as? JsonPrimitive)?.contentOrNull == "true")
        throw WebException(if (Regex("(?i)rate.?limit|quota|too many").containsMatchIn(said)) "$name の利用回数の上限に達しました" else "$name で検索できませんでした")
    return result
}

private fun JsonObject.said() = (get("content") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.text("text") }.joinToString("\n")

/** Exa の検索。キーがなければ、公式が開放している MCP のサーバーを使う。 */
class Exa(private val http: Http, private val base: String = "https://api.exa.ai", private val open: String = "https://mcp.exa.ai/mcp", private val key: () -> String?) : Search {
    override suspend fun find(query: String): List<Hit> {
        val k = key() ?: return free(query)
        val body = buildJsonObject { put("query", query); put("numResults", LIMIT); put("contents", buildJsonObject { put("highlights", true) }) }
        return parsing { root ->
            root.list("results").map { Hit(it.text("title"), it.text("url"), it.words("highlights")) }
        }(http.postJson("$base/search", body.toString(), mapOf("x-api-key" to k)).check("Exa"))
    }

    private suspend fun free(query: String): List<Hit> {
        val said = http.mcp("Exa", open, "web_search_exa", buildJsonObject { put("query", query); put("objective", query); put("numResults", LIMIT) }, emptyMap()).said()
        // 「Title: … URL: … Highlights: …」を「---」で区切った文で届く
        return said.split(Regex("(?m)^---\\s*$")).mapNotNull { part ->
            val url = Regex("(?m)^URL: *(\\S+)").find(part)?.groupValues?.get(1) ?: return@mapNotNull null
            Hit(Regex("(?m)^Title: *(.*)$").find(part)?.groupValues?.get(1).orEmpty().trim(), url, part.substringAfter("\nHighlights:", part.substringAfter("\nText:", "")).trim())
        }.web()
    }
}

/** Parallel の検索。キーがなくても、回数を抑えた使い方ができる。 */
class Parallel(private val http: Http, private val base: String = "https://search.parallel.ai/mcp", private val key: () -> String?) : Search {
    /** 続けて調べていることを示すための、でたらめな番号。アプリを開くたびに変わる。 */
    private val session = java.util.UUID.randomUUID().toString()

    override suspend fun find(query: String): List<Hit> {
        val args = buildJsonObject { put("objective", query); put("search_queries", JsonArray(listOf(JsonPrimitive(query)))); put("session_id", session) }
        val r = http.mcp("Parallel", base, "web_search", args, key()?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty())
        val root = r["structuredContent"] as? JsonObject ?: runCatching { Json.parseToJsonElement(r.said()).jsonObject }.getOrElse { throw WebException("検索の応答を読めませんでした", it) }
        return root.list("results").map { Hit(it.text("title"), it.text("url"), it.words("excerpts")) }.web().take(LIMIT)
    }
}

/** Brave の、言語モデル向けに本文を抜き出した検索。 */
class Brave(private val http: Http, private val base: String = "https://api.search.brave.com", private val key: () -> String?) : Search {
    override suspend fun find(query: String): List<Hit> {
        val r = http.get("$base/res/v1/llm/context?q=${URLEncoder.encode(query, "UTF-8")}&country=jp&search_lang=jp&count=$LIMIT", headers = mapOf("X-Subscription-Token" to key.need("Brave"), "Accept" to "application/json"))
        return parsing { root -> (root["grounding"] as? JsonObject)?.list("generic").orEmpty().map { Hit(it.text("title"), it.text("url"), it.words("snippets")) } }(r.check("Brave")).take(LIMIT)
    }
}

/** Google の検索結果を返す Serper。 */
class Serper(private val http: Http, private val base: String = "https://google.serper.dev", private val key: () -> String?) : Search {
    override suspend fun find(query: String): List<Hit> {
        val r = http.postJson("$base/search", buildJsonObject { put("q", query); put("gl", "jp"); put("hl", "ja") }.toString(), mapOf("X-API-KEY" to key.need("Serper")))
        return parsing { root -> root.list("organic").map { Hit(it.text("title"), it.text("link"), it.text("snippet")) } }(r.check("Serper")).take(LIMIT)
    }
}

class You(private val http: Http, private val base: String = "https://ydc-index.io", private val key: () -> String?) : Search {
    override suspend fun find(query: String): List<Hit> {
        val body = buildJsonObject { put("query", query); put("count", LIMIT); put("extraction", buildJsonObject { put("extraction_mode", "highlights") }) }
        val r = http.postJson("$base/v1/search", body.toString(), mapOf("X-API-Key" to key.need("You.com")))
        return parsing { root ->
            (root["results"] as? JsonObject)?.list("web").orEmpty().map { h ->
                Hit(h.text("title"), h.text("url"), (h["contents"] as? JsonObject)?.words("highlights").orEmpty().ifEmpty { h.text("description") })
            }
        }(r.check("You.com")).take(LIMIT)
    }
}

/** 自分で用意した SearXNG。家の中のアドレスは [Http] が断るので、https で公開したものだけを使える。 */
class SearXNG(private val http: Http, private val address: () -> String?) : Search {
    override suspend fun find(query: String): List<Hit> {
        val base = address()?.trim()?.trimEnd('/') ?: throw WebException("SearXNG のサーバーの URL が設定されていません")
        val r = http.get("$base/search?q=${URLEncoder.encode(query, "UTF-8")}&format=json&language=ja")
        if (r.code == 403) throw WebException("SearXNG のサーバーが、JSON での応答を許していません")
        return parsing { root -> root.list("results").map { Hit(it.text("title"), it.text("url"), it.text("content")) } }(r.check("SearXNG")).take(LIMIT)
    }
}

/** 前から順に試し、使えたところで止める。[Fallen.why] に、使えなかった理由が入る。 */
class Chain(private val all: () -> List<Pair<String, Search>>) {
    class Fallen(val hits: List<Hit>, val why: String?, val by: String)

    suspend fun find(query: String): Fallen {
        val why = ArrayList<String>()
        for ((name, s) in all()) {
            try { return Fallen(s.find(query), why.joinToString("。").ifEmpty { null }, name) } catch (e: WebException) { why += e.message.orEmpty() }
        }
        throw WebException(why.joinToString("。"))
    }
}

/** Tavily の検索。キーがなければ、公式の「キーなし」の使い方をする。回数の制限があり、よく断られる。 */
class Tavily(private val http: Http, private val base: String = "https://api.tavily.com", private val key: () -> String?) : Search {
    override suspend fun find(query: String): List<Hit> {
        val k = key()
        val auth = if (k == null) "X-Tavily-Access-Mode" to "keyless" else "Authorization" to "Bearer $k"
        val r = http.postJson("$base/search", buildJsonObject { put("query", query); put("max_results", LIMIT); put("search_depth", "basic") }.toString(), mapOf(auth))
        r.check("Tavily", setOf(429, 432, 433))
        return parsing { root ->
            root.getValue("results").jsonArray.map { it.jsonObject }.map { Hit(it.text("title"), it.text("url"), it.text("content")) }
        }(r)
    }
}

/** Wikipedia の公式 API。キーは要らないが、百科事典にあることしか分からない。 */
class Wikipedia(private val http: Http, private val base: String = "https://ja.wikipedia.org") : Search {
    override suspend fun find(query: String): List<Hit> {
        val q = URLEncoder.encode(query, "UTF-8")
        val r = http.get("$base/w/api.php?action=query&generator=search&gsrsearch=$q&gsrlimit=$LIMIT&prop=extracts%7Cinfo&exintro=1&explaintext=1&exlimit=$LIMIT&inprop=url&format=json&formatversion=2")
        if (r.code != 200) throw WebException("Wikipedia が応答しませんでした（${r.code}）")
        return parsing { root ->
            val pages = root["query"]?.jsonObject?.get("pages")?.jsonArray.orEmpty().map { it.jsonObject }
            pages.sortedBy { it["index"]?.jsonPrimitive?.intOrNull ?: 99 }.map { Hit(it.text("title"), it.text("fullurl"), it.text("extract")) }
        }(r)
    }
}

private const val LIMIT = 5

private fun JsonObject.list(name: String): List<JsonObject> = (get(name) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
private fun JsonObject.words(name: String) = (get(name) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n")
private fun List<Hit>.web() = filter { it.url.startsWith("https://") || it.url.startsWith("http://") }

private fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()

private fun parsing(block: (JsonObject) -> List<Hit>): (Response) -> List<Hit> = { r ->
    val hits = try { block(Json.parseToJsonElement(r.body.decodeToString()).jsonObject) } catch (e: Exception) { throw WebException("検索の応答を読めませんでした", e) }
    hits.web()
}

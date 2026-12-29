package com.mobilellm.web

import com.mobilellm.core.ResearchTools
import com.mobilellm.core.Risk
import com.mobilellm.core.Tool
import com.mobilellm.core.ToolArgs
import com.mobilellm.core.ToolResult
import com.mobilellm.core.passages
import java.net.URI
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Web を検索するツールと、ページを読むツール。
 * 開けるのは、検索で見つけたページと、利用者が自分で書いた URL だけにする。
 * モデルに自由な URL を開かせると、ページに仕込まれた指示に釣られて、会話の内容を URL に載せて送ってしまうおそれがある。
 */
class WebTools(
    private val http: Http,
    private val chain: Chain,
    /** 1回の結果に使える文字数。 */
    private val limit: () -> Int = { ResearchTools.RESULT_CHARS },
    /** PDF から文を取り出す。取り出せなければ null。 */
    private val pdf: suspend (ByteArray) -> String? = { null },
) {
    private val found = LinkedHashMap<Int, Hit>()
    private var next = 1
    private val written = LinkedHashSet<String>()

    /** 利用者の発言にある URL を、開いてよいものとして覚える。 */
    fun permit(userText: String) = synchronized(this) {
        URL_IN_TEXT.findAll(userText).mapNotNullTo(written) { normal(it.value) }
        Unit
    }

    val search = object : Tool {
        override val spec = ResearchTools.webSearch
        override fun risk(args: ToolArgs) = Risk.Auto
        override fun preview(args: ToolArgs) = "Web を検索: ${args.text("query")}"
        override suspend fun execute(args: ToolArgs): ToolResult {
            val query = args.text("query")
            val answer = try { chain.find(query) } catch (e: WebException) { return ToolResult.Fail("検索できませんでした。${e.message}。調べられなかったことを利用者に伝えてください。") }
            val note = answer.why?.let { "$it。代わりに " + if ("Wikipedia" in answer.by) "Wikipedia だけを探しました。" else "${answer.by} で探しました。" }
            val hits = answer.hits
            if (hits.isEmpty()) return ToolResult.Ok(JsonPrimitive(note.orEmpty() + "見つかりませんでした。語を減らすか、日本語の別の語で探してください。"), note)
            val numbered = synchronized(this@WebTools) {
                hits.map { h ->
                    val n = found.entries.firstOrNull { it.value.url == h.url }?.key ?: next++
                    found[n] = h
                    while (found.size > KEEP) found.remove(found.keys.first())
                    n to h
                }
            }
            val max = limit()
            var room = max - 60 * hits.size - 60
            fun result() = buildJsonObject {
                val sizes = share(hits.map { it.text.length }, room)
                note?.let { put("note", it) }
                put("rule", "ここに書かれていないことは推測せず、read_page に番号を渡して読む")
                put("results", JsonArray(numbered.mapIndexed { i, (n, h) -> JsonPrimitive("[$n] ${h.title.take(40)}（${host(h.url)}）${passages(h.text, query, sizes[i]).replace('\n', ' ')}") }))
            }
            while (result().toString().length > max && room > 200) room = room * 9 / 10
            // 記録に出す分。題名と住所の間はタブ
            return ToolResult.Ok(result(), (listOfNotNull(note) + hits.map { "${it.title.replace(Regex("\\s+"), " ").take(60)}\t${it.url}" }).joinToString("\n"))
        }
    }

    val read = object : Tool {
        override val spec = ResearchTools.readPage
        override fun risk(args: ToolArgs) = Risk.Auto
        override fun preview(args: ToolArgs) = "ページを読む: ${args.text("page")}"

        override fun refuse(args: ToolArgs): String? =
            if (target(args.text("page")) == null) "page には、検索結果の番号（例: 2）か、利用者が書いた URL を渡してください。まだ検索していなければ、先に web_search を使ってください。" else null

        override suspend fun execute(args: ToolArgs): ToolResult {
            val hit = target(args.text("page")) ?: return ToolResult.Fail("そのページは分かりません。もう一度検索してください。")
            val want = args.text("looking_for")
            val page = try { load(hit) } catch (e: WebException) {
                if (hit.text.isBlank()) return ToolResult.Fail("ページを読めませんでした。${e.message}。")
                null to "ページを開けませんでした（${e.message}）。検索結果にあった抜き書き:\n${hit.text}"
            }
            val title = page.first?.ifBlank { null } ?: hit.title.ifBlank { host(hit.url) }
            val max = limit()
            var size = max - 120
            fun result() = buildJsonObject { put("title", title.take(60)); put("site", host(hit.url)); put("text", passages(page.second, "$want ${hit.title}", size)) }
            while (result().toString().length > max && size > 100) size = size * 9 / 10
            return ToolResult.Ok(result(), "${title.replace('\n', ' ').take(80)}\n${hit.url}")
        }
    }

    private suspend fun load(hit: Hit): Pair<String?, String> {
        val r = http.get(hit.url)
        if (r.code != 200) throw WebException(when (r.code) { 401, 403 -> "サイトが読み取りを断りました"; 404, 410 -> "ページがありません"; else -> "応答 ${r.code}" })
        val type = r.type.lowercase()
        val page = when {
            "html" in type || type.isEmpty() -> PageText.of(r.body, r.type, r.url.toString()).let { it.title to it.text }
            "pdf" in type -> null to (pdf(r.body) ?: throw WebException("PDF から文を取り出せませんでした"))
            type.startsWith("text/") || "json" in type || "xml" in type -> null to r.body.decodeToString()
            else -> throw WebException("文章のページではありません")
        }
        if (page.second.length < 40) throw WebException("本文が見つかりませんでした")
        return page
    }

    private fun target(page: String): Hit? = synchronized(this) {
        val p = java.text.Normalizer.normalize(page.trim(), java.text.Normalizer.Form.NFKC)
        Regex("\\[?(\\d{1,6})]?").matchEntire(p)?.let { return@synchronized found[it.groupValues[1].toInt()] }
        val url = normal(p) ?: return@synchronized null
        found.values.firstOrNull { normal(it.url) == url } ?: if (url in written) Hit("", url, "") else null
    }

    /** [first] が使えなければ [second] を使う。 */
    constructor(http: Http, first: Search, second: Search, limit: () -> Int = { ResearchTools.RESULT_CHARS }, pdf: suspend (ByteArray) -> String? = { null }) :
        this(http, Chain { listOf("" to first, "Wikipedia" to second) }, limit, pdf)

    companion object {
        private const val KEEP = 100
        private val URL_IN_TEXT = Regex("https?://[!-~&&[^\\s\"'<>()\\[\\]{}|\\\\^`]]+")

        /** 暗号化しない接続は使わないので、https に直す。 */
        private fun normal(url: String): String? {
            if (!url.startsWith("http")) return null
            return runCatching { URI(url.trimEnd('.', ',', '/').substringBefore('#').replaceFirst(Regex("^http://"), "https://")).toString() }.getOrNull()
        }

        /** [room] 字を分け合う。短いものは全文を入れ、余りを長いものへ回す。 */
        fun share(lengths: List<Int>, room: Int): List<Int> {
            val out = IntArray(lengths.size)
            var left = room
            lengths.indices.sortedBy { lengths[it] }.forEachIndexed { k, i -> out[i] = minOf(lengths[i], left / (lengths.size - k)); left -= out[i] }
            return out.map { maxOf(it, 20) }
        }

        fun host(url: String) = runCatching { URI(url).host }.getOrNull()?.removePrefix("www.") ?: "?"
    }
}

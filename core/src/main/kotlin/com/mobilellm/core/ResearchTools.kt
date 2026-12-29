package com.mobilellm.core

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** Web を調べる2つのツールと、長い添付を読むツールの仕様。使えるときだけモデルに見せる。 */
object ResearchTools {
    /** 1回の結果に入れる文字数。文脈長が 4096 のときの値で、長くすれば比例して増やす。 */
    const val RESULT_CHARS = 1100

    val webSearch = ToolSpec(
        "web_search", "Web を検索する。新しい情報、店や製品、知らないことや確かでないことを聞かれたら必ず使う", Effect.Read,
        listOf(Param("query", ParamType.Text(100), "検索する語。短い語を空白で区切る。個人的な情報は入れない")),
        only = Only.Web, longResult = true,
    )
    val readPage = ToolSpec(
        "read_page", "検索で見つけたページを開いて読む。検索結果の短い抜き書きだけでは足りないときに使う", Effect.Read,
        listOf(
            Param("page", ParamType.Text(500), "検索結果の番号。利用者が書いた URL でもよい"),
            Param("looking_for", ParamType.Text(100), "ページの中で知りたいこと"),
        ),
        only = Only.Web, longResult = true,
    )
    val readFile = ToolSpec(
        "read_file", "添付ファイルの、見せていない部分から探して読む", Effect.Read,
        listOf(Param("looking_for", ParamType.Text(100), "知りたいこと。文書に出てきそうな語で書く")),
        only = Only.LongFile, longResult = true,
    )
    val all = listOf(webSearch, readPage, readFile)
}

/** 会話に添えられた長い文書から、[question] に関わる箇所を抜き出す。 */
fun hintFrom(files: List<FileRef>, question: String, limit: Int): String =
    files.filter { it.long && File(it.path).canRead() }.let { if (it.isEmpty()) "" else hint(it.map { f -> f to File(f.path).readText() }, question, limit) }

/** 資料集から、[question] に関わる箇所を抜き出す。 */
fun libraryHint(files: List<FileRef>, question: String, limit: Int): String {
    val found = gather(files.filter { File(it.path).canRead() }.map { it.name to File(it.path).readText() }, question, limit)
    return if (found.isEmpty()) "" else found.entries.joinToString("") { (name, text) -> "資料「$name」のうち、次の質問に関係しそうな箇所:\n$text\n" } + "（資料の抜き出しはここまで）\n"
}

/** 長い添付の、見せていない部分から探して読む。[library] は、会話で使っている資料集。 */
class FileTool(private val limit: () -> Int, private val library: suspend () -> List<FileRef> = { emptyList() }, private val files: suspend () -> List<FileRef>) : Tool {
    override val spec = ResearchTools.readFile
    override fun risk(args: ToolArgs) = Risk.Auto
    override fun preview(args: ToolArgs) = "添付を読む: ${args.text("looking_for")}"

    override suspend fun execute(args: ToolArgs): ToolResult {
        val long = files().filter { it.long && File(it.path).canRead() }
        val shelf = library().filter { File(it.path).canRead() }
        if (shelf.isNotEmpty()) {
            val all = (long + shelf).map { it.name to File(it.path).readText() }
            var size = limit() - 60
            fun result() = JsonArray(gather(all, args.text("looking_for"), size).map { (name, text) -> JsonPrimitive("$name: $text") })
            var r = result()
            while (r.toString().length > limit() && size > 100) { size = size * 9 / 10; r = result() }
            return ToolResult.Ok(if (r.isEmpty()) JsonPrimitive("見つかりませんでした。別の語で探してください。") else r)
        }
        if (long.isEmpty()) return ToolResult.Fail("読める添付ファイルがありません。")
        var size = (limit() - 60) / long.size - 30
        fun result() = JsonArray(long.map { JsonPrimitive("${it.name}: ${passages(File(it.path).readText(), args.text("looking_for"), size)}") })
        var r = result()
        while (r.toString().length > limit() && size > 100) { size = size * 9 / 10; r = result() }
        return ToolResult.Ok(r)
    }
}

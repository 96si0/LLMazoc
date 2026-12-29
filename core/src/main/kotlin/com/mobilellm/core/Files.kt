package com.mobilellm.core

enum class FileKind { Image, Text }

/**
 * 利用者が発言に添えたファイル。中身は端末の中の [path] に写してある。
 * 文書なら、[excerpt] は発言と一緒にモデルへ見せる冒頭で、[chars] は全体の文字数。
 */
data class FileRef(val name: String, val kind: FileKind, val path: String, val excerpt: String = "", val chars: Int = 0) {
    /** 冒頭だけでは足りず、続きを読む手段が要る文書。 */
    val long get() = kind == FileKind.Text && chars > excerpt.length
}

/** 画像1枚に使うトークン数。推論エンジンにも同じ値を渡す。E2B のファイルは 280 までしか受け付けない。 */
const val IMAGE_TOKENS = 280

/** 発言と添付を、モデルに渡す形にする。資料を先に、問いを後に置く。 */
fun userSeed(text: String, files: List<FileRef>): SeedMessage.User {
    if (files.isEmpty()) return SeedMessage.User(text)
    val docs = files.filter { it.kind == FileKind.Text }
    val images = files.filter { it.kind == FileKind.Image }
    fun doc(f: FileRef, body: String) = "添付ファイル「${f.name}」の内容:\n$body\n（「${f.name}」はここまで）\n"
    val full = docs.joinToString("") { f ->
        doc(f, f.excerpt + if (f.long) "\n…（全部で約${f.chars}字のうち、見せているのは冒頭だけ。続きや、ここにないことは read_file で読む）" else "")
    }
    val brief = docs.joinToString("") { f -> doc(f, f.excerpt.take(BRIEF_CHARS) + if (f.chars > BRIEF_CHARS) "…（以下省略）" else "") } +
        images.joinToString("") { "（画像「${it.name}」を送ったが、いまはもう見えない）\n" }
    return SeedMessage.User(full + text, images.map { it.path }, brief + text)
}

private const val BRIEF_CHARS = 100

/**
 * 長い文書から、[query] に関わる箇所を [limit] 字まで抜き出し、元の順に並べる。
 * 日本語は語の区切りがないので、2文字ずつの一致で比べる。どの箇所とも合わなければ、冒頭を返す。
 */
fun passages(text: String, query: String, limit: Int): String {
    val clean = clean(text)
    if (clean.length <= limit) return clean
    return relevant(clean, query, limit) ?: (clean.take(limit - 1) + "…")
}

private fun clean(text: String) = text.replace(Regex("[ \\t\\u3000]+"), " ").replace(Regex(" ?\\n[ \\n]*"), "\n").trim()

/**
 * 長い添付から、[question] に関わる箇所を先に抜き出しておく。なければ空。
 * 小さいモデルは、続きを読むツールを使わずに「書いてありません」と答えることが多い。
 */
fun hint(files: List<Pair<FileRef, String>>, question: String, limit: Int): String {
    val parts = files.mapNotNull { (f, text) ->
        relevant(clean(text), question, limit / files.size)?.takeIf { p -> p.lines().any { it.trimStart('…') !in clean(f.excerpt) } }?.let { "「${f.name}」のうち、次の質問に関係しそうな箇所:\n$it\n" }
    }
    return if (parts.isEmpty()) "" else parts.joinToString("") + "（抜き出しはここまで）\n"
}

/**
 * 資料集の全体から、[question] に関わる箇所を合わせて [limit] 字まで集め、資料ごとにまとめる。なければ空の表。
 * 資料ごとに同じ字数を割り当てると、関係のない資料に取られてしまうので、箇所どうしで比べる。
 */
fun gather(files: List<Pair<String, String>>, question: String, limit: Int): Map<String, String> {
    val owners = ArrayList<Int>()
    val chunks = ArrayList<String>()
    files.forEachIndexed { i, (_, text) -> chunks(clean(text)).forEach { owners += i; chunks += it } }
    val picked = pick(chunks, question, limit) ?: return emptyMap()
    return picked.entries.groupBy { owners[it.key] }.entries.associate { (f, parts) -> files[f].first to parts.joinToString("\n…") { it.value } }
}

/** [query] と合う箇所を [limit] 字まで集める。なければ null。 */
private fun relevant(clean: String, query: String, limit: Int): String? {
    val picked = pick(chunks(clean), query, limit) ?: return null
    return buildString {
        var last = -1
        for ((i, c) in picked) {
            if (isNotEmpty()) append(if (i == last + 1) "\n" else "\n…")
            append(c); last = i
        }
    }.take(limit)
}

private fun plain(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).lowercase()

private fun pick(chunks: List<String>, query: String, limit: Int): Map<Int, String>? {
    val grams = grams(query)
    // 語の組に分けるのは時間がかかるので、文字として出てこない箇所は先に除く
    val has = chunks.map { c -> if (plain(c).let { p -> grams.none { it in p } }) emptyList() else grams(c).let { g -> grams.filter { it in g } } }
    val seen = grams.associateWith { g -> has.count { g in it } }
    // どこにでも出てくる組は、手がかりとして軽く見る
    if (has.all { it.isEmpty() }) return null
    val weight = grams.associateWith { Math.log(1.0 + chunks.size.toDouble() / maxOf(1, seen.getValue(it))) }
    val picked = sortedMapOf<Int, String>()
    val covered = HashSet<String>()
    val rest = chunks.indices.filterTo(ArrayList()) { has[it].isNotEmpty() }
    var left = limit
    while (rest.isNotEmpty() && left > 40) {
        // すでに拾った語は軽く見る。そうしないと、同じ話の段落ばかりが選ばれて、質問の残りの答えが入らない
        val i = rest.maxBy { c -> has[c].sumOf { g -> weight.getValue(g) * if (g in covered) 0.1 else 1.0 } }
        rest -= i
        val fresh = has[i].any { it !in covered }
        if (chunks[i].length + 2 <= left) picked[i] = chunks[i]
        else if (fresh) picked[i] = around(chunks[i], has[i].filter { it !in covered }, left - 3)
        else continue
        left -= picked.getValue(i).length + 2
        covered += has[i]
    }
    return picked
}

/** [chunk] のうち、[words] のどれかが出てくるあたりを [size] 字だけ取り出す。 */
private fun around(chunk: String, words: List<String>, size: Int): String {
    val at = words.map { chunk.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull() ?: 0
    val from = (at - size / 3).coerceIn(0, maxOf(0, chunk.length - size))
    return (if (from > 0) "…" else "") + chunk.substring(from, minOf(chunk.length, from + size)) + "…"
}

private const val CHUNK = 220

/** 段落で分け、短いものはつなぎ、長いものは文の終わりで切る。 */
private fun chunks(text: String): List<String> {
    val pieces = text.split('\n').flatMap { line ->
        if (line.length <= CHUNK) listOf(line)
        else line.split(Regex("(?<=[。！？!?])|(?<=\\. )")).flatMap { it.chunked(CHUNK) }
    }.filter { it.isNotBlank() }
    val out = ArrayList<String>()
    val now = StringBuilder()
    for (p in pieces) {
        if (now.isNotEmpty() && now.length + p.length > CHUNK) { out += now.toString(); now.clear() }
        if (now.isNotEmpty()) now.append('\n')
        now.append(p)
    }
    if (now.isNotEmpty()) out += now.toString()
    return out
}

/** 日本語は2文字ずつ、英数字は語ごとに取り出す。ひらがなだけの組は、助詞や語尾が多いので使わない。 */
internal fun grams(s: String): Set<String> = buildSet {
    val low = plain(s)
    for (m in Regex("[a-z0-9]+|[^\\p{Punct}\\s、。・「」（）!?a-z0-9]+").findAll(low)) {
        val w = m.value
        if (w[0].code < 0x80 || w.length == 1) add(w)
        else for (i in 0..w.length - 2) w.substring(i, i + 2).let { g -> if (g.any { it !in 'ぁ'..'ゖ' }) add(g) }
    }
}

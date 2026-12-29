package com.mobilellm.core

/** 返答を、見せ方の違うまとまりに分けたもの。[source] は、書かれたままの文。 */
sealed interface Part {
    val source: String

    data class Words(override val source: String) : Part
    /** 独立した行に置く数式。[latex] は、囲む記号を除いた中身。 */
    data class Formula(val latex: String, override val source: String) : Part
    /** どの行も、列の数を [head] にそろえてある。 */
    data class Table(val head: List<String>, val align: List<Align>, val rows: List<List<String>>, override val source: String) : Part

    enum class Align { Start, Center, End }
}

/**
 * 返答にある装飾記号を、画面での見せ方に直す。
 * 書きかけの文でも崩れないよう、閉じていない記号はそのまま残す。数式と表は、[text] では書かれたままにする。
 */
class Markdown private constructor(val text: String, val spans: List<Span>) {
    enum class Style { Bold, Italic, Code, Block, Heading, Quote, Strike, Math }
    /** [latex] は、数式のときの中身。[wide] は、大きな形で組む数式。 */
    data class Span(val start: Int, val end: Int, val style: Style, val latex: String = "", val wide: Boolean = false)

    val blocks get() = spans.filter { it.style == Style.Block }.map { text.substring(it.start, it.end) }

    companion object {
        private val FENCE = Regex("^ {0,3}(```+|~~~+)(.*)$")
        private val HEADING = Regex("^ {0,3}#{1,6} +(.+?)(?: +#+)?$")
        private val BULLET = Regex("^( *)[*+-] +(.*)$")
        private val RULE = Regex("^ {0,3}([-*_])(?: *\\1){2,} *$")
        private val QUOTE = Regex("^ {0,3}> ?(.*)$")

        private const val CODE = "(`+)(.+?)\\1(?!`)"
        // $ は値段にも使うので、内側に空白がなく、閉じた後に英数字が続かないものだけを数式とみなす
        private const val MATH = "(?<!\\\\)\\$\\$((?:\\\\.|[^$\\\\])+)\\$\\$|(?<![\\\\$])\\$(?![\\s$])((?:\\\\.|[^$\\\\])+)(?<!\\s)\\$(?![\\w$])|(?<!\\\\)\\\\\\((.+?)\\\\\\)|(?<!\\\\)\\\\\\[(.+?)\\\\]"
        private val INLINE = Regex("$CODE|$MATH|\\\\(\\$)|\\*\\*(?=\\S)(.+?)(?<=\\S)\\*\\*|~~(?=\\S)(.+?)(?<=\\S)~~|(?<![*\\w])\\*(?=[^\\s*])([^*\\n]+?)(?<=[^\\s*])\\*(?![*\\w])|\\[([^\\]\\n]+)]\\((https?://[^\\s)]+)\\)")
        private val KEPT = Regex("$CODE|$MATH")

        private val BEGIN = Regex("^\\\\begin\\{((?:equation|align|alignat|gather|multline|eqnarray|aligned|gathered|split|cases|array|[pbvBV]?matrix)\\*?)\\}")
        private val DELIMITER = Regex("^ *\\|? *:?-+:? *(?:\\| *:?-+:? *)*\\|? *$")
        private val CJK = Regex("[\\u3040-\\u30ff\\u3400-\\u9fff]")
        private const val LONGEST = 80

        fun split(source: String): List<Part> {
            if (source.none { it in "$\\|`~" }) return listOf(Part.Words(source))
            val out = ArrayList<Part>(); val lines = source.split('\n'); val words = ArrayList<String>()
            fun flush() { if (words.isNotEmpty()) out += Part.Words(words.joinToString("\n")); words.clear() }
            var i = 0
            while (i < lines.size) {
                val fence = fence(lines, i)
                val found = if (fence == null) formula(lines, i) ?: table(lines, i)
                    else if (fence.name == "math" && fence.closed && fence.end - i > 2) Part.Formula(lines.subList(i + 1, fence.end - 1).joinToString("\n").trim(), lines.subList(i, fence.end).joinToString("\n")) to fence.end
                    else null
                if (found != null) { flush(); out += found.first; i = found.second; continue }
                val next = fence?.end ?: (i + 1)
                words += lines.subList(i, next); i = next
            }
            flush()
            return out
        }

        private class Fence(val name: String, val end: Int, val closed: Boolean)

        private fun fence(lines: List<String>, i: Int): Fence? {
            val m = FENCE.matchEntire(lines[i])?.takeIf { it.groupValues[1][0] == '~' || '`' !in it.groupValues[2] } ?: return null
            val mark = m.groupValues[1]
            val close = (i + 1 until lines.size).firstOrNull { k -> lines[k].trim().let { t -> t.length >= mark.length && t.all { c -> c == mark[0] } } }
            return Fence(m.groupValues[2].trim().lowercase(), close?.plus(1) ?: lines.size, close != null)
        }

        private fun formula(lines: List<String>, i: Int): Pair<Part, Int>? {
            val first = lines[i].trim()
            val env = BEGIN.find(first)?.groupValues?.get(1)
            val open = if (env != null) "" else listOf("$$", "\\[").firstOrNull { first.startsWith(it) } ?: return null
            val close = if (env != null) "\\end{$env}" else if (open == "$$") "$$" else "\\]"
            val last = minOf(lines.size, i + LONGEST)
            for (k in i until last) {
                val line = if (k == i) first.drop(open.length) else lines[k]
                val at = line.indexOf(close)
                if (at < 0) continue
                // 式の後ろに文が続くなら、文の中の式として扱う
                if (line.substring(at + close.length).trim().trim('。', '、', '.', ',').isNotEmpty()) return null
                val head = if (k == i) "" else (listOf(first.drop(open.length)) + lines.subList(i + 1, k)).joinToString("\n") + "\n"
                val body = (head + line.take(if (env != null) at + close.length else at)).trim()
                return if (body.isEmpty()) null else Part.Formula(body, lines.subList(i, k + 1).joinToString("\n")) to k + 1
            }
            return null
        }

        private fun table(lines: List<String>, i: Int): Pair<Part, Int>? {
            if (i + 1 >= lines.size || '|' !in lines[i] || '|' !in lines[i + 1] || !DELIMITER.matches(lines[i + 1])) return null
            val head = cells(lines[i])
            val align = cells(lines[i + 1]).map { if (it.endsWith(':')) (if (it.startsWith(':')) Part.Align.Center else Part.Align.End) else Part.Align.Start }
            if (head.size != align.size) return null
            var k = i + 2
            while (k < lines.size && '|' in lines[k]) k++
            return Part.Table(head, align, lines.subList(i + 2, k).map { l -> cells(l).let { c -> List(head.size) { c.getOrElse(it) { "" } } } }, lines.subList(i, k).joinToString("\n")) to k
        }

        /** 表の1行を分ける。コードと数式の中の | では切らない。 */
        private fun cells(line: String): List<String> {
            val s = line.trim().removePrefix("|")
            val kept = KEPT.findAll(s).filter { isMath(it) }.map { it.range }.toList()
            val out = ArrayList<String>(); val now = StringBuilder(); var i = 0
            while (i < s.length) {
                val inside = kept.firstOrNull { i in it }
                when {
                    inside != null -> { now.append(s, i, inside.last + 1); i = inside.last }
                    s.startsWith("\\|", i) -> { now.append('|'); i++ }
                    s[i] == '|' -> { out += now.toString().trim(); now.clear() }
                    else -> now.append(s[i])
                }
                i++
            }
            // 行の終わりの | の後ろは、欄に数えない
            if (now.isNotBlank() || out.isEmpty()) out += now.toString().trim()
            return out.map { it.replace(Regex("<br */?>"), "\n") }
        }

        fun parse(source: String): Markdown {
            // 記号のない返答も多いので、先に見分ける
            if (source.none { it in "*`#~>[-+_$\\|" }) return Markdown(source, emptyList())
            val out = StringBuilder(); val spans = ArrayList<Span>()
            split(source).forEachIndexed { i, part ->
                if (i > 0) out.append('\n')
                val start = out.length
                when (part) {
                    is Part.Words -> words(part.source, out, spans)
                    is Part.Formula -> { out.append(part.source); spans += Span(start, out.length, Style.Math, part.latex, true) }
                    is Part.Table -> out.append(part.source)
                }
            }
            return Markdown(out.toString(), spans)
        }

        /** 読み上げるための文。記号を読んでも伝わらない数式は「数式」とだけ言い、表は欄を区切って並べる。 */
        fun spoken(source: String): String = split(source).joinToString("\n") { part ->
            when (part) {
                is Part.Formula -> "数式。"
                is Part.Table -> (listOf(part.head) + part.rows).joinToString("\n") { r -> r.joinToString("、") { spoken(it) } + "。" }
                is Part.Words -> parse(part.source).let { m ->
                    StringBuilder(m.text).apply { m.spans.filter { it.style == Style.Math }.sortedByDescending { it.start }.forEach { replace(it.start, it.end, if (it.latex.length <= 12 && it.latex.none { c -> c in "\\^_{" }) it.latex else "数式") } }.toString()
                }
            }
        }

        private fun words(source: String, out: StringBuilder, spans: MutableList<Span>) {
            val lines = source.split('\n')
            var i = 0
            while (i < lines.size) {
                if (i > 0) out.append('\n')
                val start = out.length
                val fence = fence(lines, i)
                if (fence != null) {
                    out.append(lines.subList(i + 1, if (fence.closed) fence.end - 1 else fence.end).joinToString("\n"))
                    if (out.length > start) spans += Span(start, out.length, Style.Block)
                    i = fence.end
                    continue
                }
                val line = lines[i++]
                if (RULE.matches(line)) { out.append("――――――"); continue }
                HEADING.matchEntire(line)?.let { inline(it.groupValues[1], out, spans); spans += Span(start, out.length, Style.Heading); return@let it } ?:
                QUOTE.matchEntire(line)?.let { inline(it.groupValues[1], out, spans); if (out.length > start) spans += Span(start, out.length, Style.Quote); it } ?:
                BULLET.matchEntire(line)?.let { out.append(it.groupValues[1]).append("・"); inline(it.groupValues[2], out, spans); it } ?:
                inline(line, out, spans)
            }
        }

        /** 日本語を含むのに式らしい記号がなければ、値段などの $ とみなす。 */
        private fun isMath(m: MatchResult): Boolean = m.groupValues[4].let { it.isEmpty() || !CJK.containsMatchIn(it) || it.any { c -> c in "\\^_=" } }

        private fun inline(s: String, out: StringBuilder, spans: MutableList<Span>) {
            var at = 0; var from = 0
            while (true) {
                val m = INLINE.find(s, from) ?: break
                if (!isMath(m)) { from = m.range.first + 1; continue }
                out.append(s, at, m.range.first)
                at = m.range.last + 1; from = at
                val start = out.length
                val g = m.groupValues
                fun nest(text: String, style: Style) { inline(text, out, spans); spans += Span(start, out.length, style) }
                val math = g.subList(3, 7).firstOrNull { it.isNotEmpty() }
                when {
                    g[2].isNotEmpty() -> { out.append(g[2].trim()); spans += Span(start, out.length, Style.Code) }
                    math != null -> { out.append(m.value); spans += Span(start, out.length, Style.Math, math.trim(), g[3].isNotEmpty() || g[6].isNotEmpty()) }
                    g[7].isNotEmpty() -> out.append('$')
                    g[8].isNotEmpty() -> nest(g[8], Style.Bold)
                    g[9].isNotEmpty() -> nest(g[9], Style.Strike)
                    g[10].isNotEmpty() -> nest(g[10], Style.Italic)
                    else -> { inline(g[11], out, spans); out.append("（").append(g[12]).append("）") }
                }
            }
            out.append(s, at, s.length)
        }
    }
}

/** 数式を描く部品に渡してよいか。深すぎる入れ子は、部品ごとアプリが落ちるおそれがあるので渡さない。 */
fun drawable(latex: String): Boolean {
    if (latex.isBlank() || latex.length > 3000) return false
    var depth = 0; var i = 0
    while (i < latex.length) {
        when (latex[i]) {
            '\\' -> {
                // \leftarrow などは、入れ子ではない
                when (latex.drop(i + 1).takeWhile { it.isLetter() }.take(8)) { "begin", "left" -> depth++; "end", "right" -> depth-- }
                i++
            }
            '{' -> depth++
            '}' -> depth--
        }
        if (depth > 40) return false
        i++
    }
    return true
}

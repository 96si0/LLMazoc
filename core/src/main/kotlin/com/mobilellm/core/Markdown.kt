package com.mobilellm.core

/**
 * 返答にある装飾記号を、画面での見せ方に直す。
 * 装飾しないよう指示しているが、守られないことがある。書きかけの文でも崩れないよう、閉じていない記号はそのまま残す。
 */
class Markdown private constructor(val text: String, val spans: List<Span>) {
    enum class Style { Bold, Italic, Code, Block, Heading, Quote, Strike }
    data class Span(val start: Int, val end: Int, val style: Style)

    val blocks get() = spans.filter { it.style == Style.Block }.map { text.substring(it.start, it.end) }

    companion object {
        private val FENCE = Regex("^ {0,3}(```+|~~~+)(.*)$")
        private val HEADING = Regex("^ {0,3}#{1,6} +(.+?)(?: +#+)?$")
        private val BULLET = Regex("^( *)[*+-] +(.*)$")
        private val RULE = Regex("^ {0,3}([-*_])(?: *\\1){2,} *$")
        private val QUOTE = Regex("^ {0,3}> ?(.*)$")
        private val INLINE = Regex("(`+)(.+?)\\1(?!`)|\\*\\*(?=\\S)(.+?)(?<=\\S)\\*\\*|~~(?=\\S)(.+?)(?<=\\S)~~|(?<![*\\w])\\*(?=[^\\s*])([^*\\n]+?)(?<=[^\\s*])\\*(?![*\\w])|\\[([^\\]\\n]+)]\\((https?://[^\\s)]+)\\)")

        fun parse(source: String): Markdown {
            // 記号のない返答がほとんどなので、先に見分ける
            if (source.none { it in "*`#~>[-+_" }) return Markdown(source, emptyList())
            val out = StringBuilder()
            val spans = ArrayList<Span>()
            val lines = source.split('\n')
            var i = 0
            var first = true
            fun newline() { if (!first) out.append('\n'); first = false }
            while (i < lines.size) {
                val line = lines[i++]
                val fence = FENCE.matchEntire(line)?.takeIf { it.groupValues[1][0] == '~' || '`' !in it.groupValues[2] }
                if (fence != null) {
                    val mark = fence.groupValues[1]
                    val close = (i until lines.size).firstOrNull { k -> lines[k].trim().let { t -> t.length >= mark.length && t.all { c -> c == mark[0] } } } ?: lines.size
                    newline()
                    val start = out.length
                    out.append(lines.subList(i, close).joinToString("\n"))
                    if (out.length > start) spans += Span(start, out.length, Style.Block)
                    i = close + 1
                    continue
                }
                newline()
                val start = out.length
                if (RULE.matches(line)) { out.append("――――――"); continue }
                HEADING.matchEntire(line)?.let { inline(it.groupValues[1], out, spans); spans += Span(start, out.length, Style.Heading); return@let it } ?:
                QUOTE.matchEntire(line)?.let { inline(it.groupValues[1], out, spans); if (out.length > start) spans += Span(start, out.length, Style.Quote); it } ?:
                BULLET.matchEntire(line)?.let { out.append(it.groupValues[1]).append("・"); inline(it.groupValues[2], out, spans); it } ?:
                inline(line, out, spans)
            }
            return Markdown(out.toString(), spans)
        }

        private fun inline(s: String, out: StringBuilder, spans: MutableList<Span>) {
            var at = 0
            for (m in INLINE.findAll(s)) {
                out.append(s, at, m.range.first)
                at = m.range.last + 1
                val start = out.length
                val (_, code, bold, strike, italic, name, url) = m.destructured
                when {
                    code.isNotEmpty() -> { out.append(code.trim()); spans += Span(start, out.length, Style.Code) }
                    bold.isNotEmpty() -> { inline(bold, out, spans); spans += Span(start, out.length, Style.Bold) }
                    strike.isNotEmpty() -> { inline(strike, out, spans); spans += Span(start, out.length, Style.Strike) }
                    italic.isNotEmpty() -> { inline(italic, out, spans); spans += Span(start, out.length, Style.Italic) }
                    else -> { inline(name, out, spans); out.append("（").append(url).append("）") }
                }
            }
            out.append(s, at, s.length)
        }
    }
}

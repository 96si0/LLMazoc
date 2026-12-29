package com.mobilellm.web

import java.io.ByteArrayInputStream
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeVisitor

/** ページの本文。案内やメニューは省く。 */
class PageText(val title: String, val text: String) {
    companion object {
        private const val NOISE = "script,style,noscript,template,svg,iframe,form,button,nav,header,footer,aside,[hidden],[aria-hidden=true],[role=navigation],[role=banner],[role=contentinfo]," +
            // 脚注は書名や日付が多く、本文より質問に合って見えてしまう
            ".reflist,.references,sup.reference,.mw-editsection,[role=doc-endnotes],[role=doc-bibliography]"
        private val INLINE = setOf("td", "th")

        /** 見えない要素に紛れ込ませた指示を拾わないよう、隠されたものは先に除く。 */
        fun of(body: ByteArray, type: String, url: String): PageText {
            val charset = Regex("charset=[\"']?([\\w-]+)", RegexOption.IGNORE_CASE).find(type)?.groupValues?.get(1)?.takeIf { runCatching { charset(it) }.isSuccess }
            val doc = Jsoup.parse(ByteArrayInputStream(body), charset, url)
            val title = doc.title().trim()
            doc.select("[style]").filter { Regex("display\\s*:\\s*none|visibility\\s*:\\s*hidden|font-size\\s*:\\s*0").containsMatchIn(it.attr("style").lowercase()) }.forEach { it.remove() }
            val whole = doc.body().clone()
            doc.select(NOISE).remove()
            val main = doc.select("main,article,[role=main]").maxByOrNull { it.text().length }
            val best = listOfNotNull(main, doc.body()).map(::plain).firstOrNull { it.length > 200 }
                ?: plain(whole.also { it.select("script,style,noscript,template,svg,iframe,[hidden]").remove() })
            return PageText(title, best)
        }

        private fun plain(root: Element): String {
            val out = StringBuilder()
            root.traverse(object : NodeVisitor {
                override fun head(node: Node, depth: Int) {
                    when (node) {
                        is TextNode -> out.append(node.wholeText.replace(Regex("\\s+"), " "))
                        is Element -> if (node.normalName() == "br" || (node.isBlock && node.normalName() !in INLINE)) out.append('\n')
                    }
                }
                override fun tail(node: Node, depth: Int) {
                    if (node is Element) when {
                        node.normalName() in INLINE -> out.append(" | ")
                        node.isBlock -> out.append('\n')
                    }
                }
            })
            return out.lines().map { it.trim().removeSuffix("|").trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        }
    }
}

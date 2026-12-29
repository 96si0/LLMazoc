package com.mobilellm.core

import com.mobilellm.core.Markdown.Style
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MarkdownTest {
    private fun math(s: String) = Markdown.parse(s).spans.filter { it.style == Style.Math }.map { it.latex }

    @Test fun 文の中の数式を見つけ中身を変えない() {
        assertEquals(listOf("a*b*c", "x_1"), math("式 \$a*b*c\$ と \\(x_1\\) です"))
        val s = "**太字の \$x^2\$** と \$\\frac{1}{2}\$、\$y\$。"; val m = Markdown.parse(s)
        assertEquals("太字の \$x^2\$ と \$\\frac{1}{2}\$、\$y\$。", m.text)
        m.spans.filter { it.style == Style.Math }.forEach { assertEquals("\$${it.latex}\$", m.text.substring(it.start, it.end)) }
        assertEquals(listOf("a+b"), math("文中の \$\$a+b\$\$ です")); assertTrue(Markdown.parse("文中の \$\$a+b\$\$ です").spans.single().wide)
        assertEquals(listOf("速度 = \\frac{距離}{時間}"), math("\$速度 = \\frac{距離}{時間}\$"))
    }

    @Test fun 値段やコードの記号は数式にしない() {
        for (s in listOf("\$5 と \$10", "\$5、\$10です", "\$5-\$10", "価格は\$5または約\$で", "書きかけの \$x^2", "\$HOME/\$USER")) { assertEquals(emptyList(), math(s), s); assertEquals(s, Markdown.parse(s).text) }
        assertEquals(emptyList(), math("`\$x\$` と\n```\n\$y\$\n\$\$\nz\n\$\$\n```")); assertEquals("\$5", Markdown.parse("\\\$5").text)
        assertEquals(1, Markdown.split("```\n\$\$\nz\n\$\$\n| a | b |\n|---|---|\n```").size)
    }

    @Test fun 独立した数式を分ける() {
        val s = "解は\n\$\$\nx = 1\n+ 2\n\$\$\n次に\n\\[ y \\]。\n\\begin{align}\na &= b \\\\\n- c\n\\end{align}\n終わり"
        val p = Markdown.split(s)
        assertEquals(listOf("x = 1\n+ 2", "y", "\\begin{align}\na &= b \\\\\n- c\n\\end{align}"), p.filterIsInstance<Part.Formula>().map { it.latex })
        assertEquals(s, p.joinToString("\n") { it.source }); assertEquals(s, Markdown.parse(s).text)
        assertEquals(listOf("z"), Markdown.split("```math\nz\n```").map { assertIs<Part.Formula>(it).latex })
        // 閉じるまでは文のまま
        assertIs<Part.Words>(Markdown.split("\$\$\nx = 1").single()); assertIs<Part.Words>(Markdown.split("\$\$x\$\$ の値は").single())
    }

    @Test fun 表を分け列をそろえる() {
        val s = "比較:\n| 項目 | 値 | 式 |\n|:--|--:|:-:|\n| **a** | 1 | \$|x|\$ |\n| b\\|c | `p|q` |\n\n後"
        val t = Markdown.split(s).filterIsInstance<Part.Table>().single()
        assertEquals(listOf("項目", "値", "式"), t.head); assertEquals(listOf(Part.Align.Start, Part.Align.End, Part.Align.Center), t.align)
        assertEquals(listOf(listOf("**a**", "1", "\$|x|\$"), listOf("b|c", "`p|q`", "")), t.rows)
        assertEquals(s, Markdown.split(s).joinToString("\n") { it.source }); assertTrue(s.lines()[1] in Markdown.parse(s).text)
        assertEquals(listOf(listOf("\$5", "\$6")), Markdown.split("a | b\n--- | ---\n\$5 | \$6").filterIsInstance<Part.Table>().single().rows)
        for (no in listOf("a | b", "a | b\n---", "| a | b |\n|---|", "真 | 偽\nです")) assertIs<Part.Words>(Markdown.split(no).single(), no)
    }

    @Test fun 読み上げでは記号を読まない() {
        assertEquals("x は 数式 です\n数式。\n名前、値。\na、1。", Markdown.spoken("\$x\$ は \$\\sqrt{2}\$ です\n\$\$y^2\$\$\n| 名前 | 値 |\n|---|---|\n| **a** | 1 |"))
    }

    @Test fun 描けない式は渡さない() {
        assertTrue(drawable("\\left(\\frac{a}{b}\\right)")); assertFalse(drawable("{".repeat(50) + "}".repeat(50))); assertFalse(drawable("x".repeat(4000))); assertFalse(drawable(" "))
        assertTrue(drawable("\\{a\\}".repeat(60)))
    }
}

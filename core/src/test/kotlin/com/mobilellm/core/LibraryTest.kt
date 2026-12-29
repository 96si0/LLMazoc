package com.mobilellm.core

import java.io.File
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject

class LibraryTest {
    private val now = LocalDateTime.of(2026, 12, 29, 9, 5)

    @Test fun 定型文に日付と入力した値を入れる() {
        val t = "{{CURRENT_DATE}}（{{CURRENT_WEEKDAY}}）{{CURRENT_TIME}}に{{相手 | text:placeholder=\"例: 母\":required}}へ、{{調子 | select:options=[\"丁寧\",\"気軽\"]:default=\"丁寧\"}}に。{{相手}} {{CLIPBOARD}}"
        assertEquals(listOf(
            Prompts.Field("相手", Prompts.Kind.Text, "例: 母", required = true),
            Prompts.Field("調子", Prompts.Kind.Select, default = "丁寧", options = listOf("丁寧", "気軽"))), Prompts.fields(t))
        assertEquals("2026-12-29（火曜日）09:05に{{x}}へ、気軽に。{{x}} 写し", Prompts.fill(t, now, mapOf("相手" to "{{x}}", "調子" to "気軽")) { "写し" })
        assertEquals(Prompts.Kind.Text, Prompts.fields("{{a | select}}").single().kind); assertEquals("{ {a}", Prompts.fill("{ {a}", now))
        assertTrue(Prompts.usesClipboard("{{ CLIPBOARD }}") && !Prompts.usesClipboard("CLIPBOARD"))
        assertEquals("要約", Prompts.typing("/要約")); assertEquals("", Prompts.typing("／")); assertEquals(null, Prompts.typing("a/b")); assertEquals(null, Prompts.typing("/a b"))
    }

    @Test fun 装飾記号を見た目に直し書きかけは残す() {
        val m = Markdown.parse("# 見出し\n- **太字**と`a*b*`\n* [題](https://e.com/a)\n```kotlin\nval x = \"**\"\n```\n> 引用\n5 * 3 * 2 = 30 と **途中")
        assertEquals("見出し\n・太字とa*b*\n・題（https://e.com/a）\nval x = \"**\"\n引用\n5 * 3 * 2 = 30 と **途中", m.text)
        assertEquals(listOf("val x = \"**\""), m.blocks)
        fun of(s: Markdown.Style) = m.spans.filter { it.style == s }.map { m.text.substring(it.start, it.end) }
        assertEquals(listOf("太字"), of(Markdown.Style.Bold)); assertEquals(listOf("a*b*"), of(Markdown.Style.Code)); assertEquals(listOf("見出し"), of(Markdown.Style.Heading)); assertEquals(listOf("引用"), of(Markdown.Style.Quote))
        assertEquals("a\nb", Markdown.parse("```\na\nb").text); assertEquals("", Markdown.parse("").text)
        val plain = "普通の文。\n\n2行目 snake_case_name 1-2"; assertEquals(plain, Markdown.parse(plain).text)
    }

    @Test fun 記憶は関係するものだけを上限まで伝える() {
        val all = listOf(Memory(1, "利用者の名前は山田", true), Memory(2, "妹の誕生日は5月3日", false), Memory(3, "辛い物が苦手", false), Memory(4, "あ".repeat(200), true), Memory(5, "い".repeat(200), true))
        assertContains(Memory.always(all), "山田"); assertTrue("いい" !in Memory.always(all)); assertEquals("", Memory.always(all.drop(1).take(2)))
        assertContains(Memory.related(all, "妹の誕生日はいつ？"), "5月3日"); assertTrue("辛い" !in Memory.related(all, "妹の誕生日はいつ？"))
        assertEquals("", Memory.related(all, "ありがとうございます")); assertTrue("山田" !in Memory.related(all, "山田の名前"))
    }

    @Test fun 記憶するツールは必ず承認を求める() = runTest {
        val kept = ArrayList<String>()
        val tool = MemoryTool(object : MemoryBook { override suspend fun memories() = emptyList<Memory>(); override suspend fun remember(text: String, always: Boolean): Long { kept += text; return 1 } })
        val v = assertIs<Verdict.Ask>(ToolGate(ToolRegistry(listOf(tool))).check(RawToolCall("remember", JsonObject(mapOf("fact" to JsonPrimitive("辛い物が苦手"))))))
        assertContains(v.tool.preview(v.args), "「辛い物が苦手」"); assertTrue(kept.isEmpty())
    }

    @Test fun 資料集は関係する資料から集める() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("lib").toFile()
        try {
            fun file(name: String, text: String) = FileRef(name, FileKind.Text, File(dir, name).apply { writeText(text) }.path, "", text.length)
            val noise = (1..12).map { file("n$it.txt", "関係のない説明文が続きます。".repeat(60)) }
            val shelf = noise + file("規約.txt", "第1条 総則。\n".repeat(80) + "第9条 解約の手数料は2,200円とする。\n" + "附則。\n".repeat(80)) + file("消えた.txt", "x").also { File(it.path).delete() }
            val hint = libraryHint(shelf, "解約の手数料はいくら？", 600)
            assertContains(hint, "「規約.txt」"); assertContains(hint, "2,200円"); assertTrue(hint.length < 800 && "n1.txt" !in hint)
            assertEquals("", libraryHint(shelf, "ありがとう", 600)); assertEquals("", libraryHint(emptyList(), "解約", 600))
            val tool = FileTool({ 500 }, { shelf }) { emptyList() }
            val v = assertIs<Verdict.Run>(ToolGate(ToolRegistry(listOf(tool))).check(RawToolCall("read_file", JsonObject(mapOf("looking_for" to JsonPrimitive("解約の手数料"))))))
            val r = tool.execute(v.args).toModelJson(2000); assertContains(r, "2,200円"); assertTrue(r.length < 600)
        } finally { dir.deleteRecursively() }
    }

    @Test fun 大きな資料集でも待たせない() {
        val text = (1..9000).joinToString("\n") { "第${it}条 甲は乙に対し、第${it % 97}号の定めに従って通知し、その控えを保管するものとする。Section $it applies to all parties without exception, and shall be recorded." }
        val start = System.nanoTime()
        assertTrue(gather(listOf("a" to text), "通知の控えはどう保管する？", 600).isNotEmpty())
        val ms = (System.nanoTime() - start) / 1_000_000
        println("資料集 ${text.length}字: ${ms}ms"); assertTrue(ms < 5000, "$ms")
    }
}

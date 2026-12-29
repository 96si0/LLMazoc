package com.mobilellm.core

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FilesTest {
    private val image = FileRef("a.jpg", FileKind.Image, "/x/a")
    private val short = FileRef("s.txt", FileKind.Text, "/x/s", "全文です", 4)
    private val long = FileRef("l.pdf", FileKind.Text, "/x/l", "冒頭", 9000)

    @Test fun 添付は発言の前に置き画像は場所で渡す() {
        val s = userSeed("要約して", listOf(image, short, long))
        assertEquals(listOf("/x/a"), s.images)
        assertTrue(s.text.endsWith("要約して") && s.text.indexOf("全文です") < s.text.indexOf("要約して"))
        assertContains(s.text, "約9000字"); assertContains(s.text, "read_file")
        assertFalse("read_file" in userSeed("x", listOf(short)).text)
        assertContains(s.brief!!, "もう見えない")
        assertEquals(SeedMessage.User("素"), userSeed("素", emptyList()))
        assertTrue(s.estimate() > IMAGE_TOKENS)
    }

    @Test fun 知りたい箇所を元の順に抜き出す() {
        val filler = (1..60).joinToString("\n") { "第${it}条 この項目には、とくに変わったことは書かれていない。手続きは別に定める。" }
        val text = "$filler\n返品は、商品が届いてから8日以内に限り受け付ける。\n$filler\n送料は、返品のときは購入者が負担する。\n$filler"
        val p = passages(text, "返品 期限", 600)
        assertTrue(p.length <= 600)
        assertContains(p, "8日以内"); assertContains(p, "購入者が負担")
        assertTrue(p.indexOf("8日以内") < p.indexOf("購入者が負担"))
    }

    @Test fun 同じ話の段落ばかりを選ばず質問の残りの答えも入れる() {
        val same = (1..8).joinToString("\n") { "世界文化遺産への登録について、${it}つ目の話。" + "世界文化遺産の登録は大きな出来事だった。".repeat(9) }
        val p = passages("山の標高は3776mである。" + "静かな山だ。".repeat(30) + "\n" + same, "標高と世界文化遺産の登録", 400)
        assertTrue(p.length <= 400)
        assertContains(p, "3776m"); assertContains(p, "世界文化遺産")
    }

    @Test fun 質問に関わる箇所があるときだけ先に渡す() {
        val body = "冒頭\n" + (1..80).joinToString("\n") { "第${it}条 施設では静かに行動すること。" + "係員の案内に従う。".repeat(3) } + "\n年会費は4,800円とする。"
        val f = FileRef("規約.pdf", FileKind.Text, "/x", body.take(200), body.length)
        assertContains(hint(listOf(f to body), "年会費はいくらですか。", 400), "4,800円")
        assertEquals("", hint(listOf(f to body), "ありがとう", 400))
        assertEquals("", hint(emptyList(), "年会費", 400))
        assertTrue(hint(listOf(f to body), "年会費", 400).length < 500)
    }

    @Test fun 短い文は全部で合わなければ冒頭を返す() {
        assertEquals("a b\nc", passages(" a  b \n\n c", "x", 100))
        val t = "あ".repeat(500) + "。" + "い".repeat(500)
        assertEquals(100, passages(t, "zzz", 100).length)
        assertTrue(passages("重要".repeat(400), "重要", 100).length <= 100)
        assertContains(passages("filler text. ".repeat(100) + "The Release date is May 3. " + "filler text. ".repeat(100), "release DATE", 300), "May 3")
    }
}

package com.mobilellm.data

import com.mobilellm.core.*
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class StoreTest {
    private val dir: File = Files.createTempDirectory("store").toFile()
    private val path = File(dir, "a.db").path
    private var db = Db(path)
    private var clock = 1000L
    private val chat get() = ChatStore(db) { clock++ }
    private val notes get() = Notes(db) { clock++ }
    private val add = RawToolCall("add_event", buildJsonObject { put("title", "歯医者") })
    private val broken = RawToolCall("add_event", null)

    @AfterTest fun clean() { db.close(); dir.deleteRecursively() }

    /** アプリが落ちて、開き直したのと同じ状態にする。 */
    private fun reopen() { db.close(); db = Db(path) }

    @Test fun 会話とツールの記録が開き直しても同じ() = runBlocking {
        val c = chat.createConversation("\n歯医者の予定を" + "あ".repeat(40))
        val t = chat.beginTurn(c, "追加して")
        val m = chat.addCalls(t, "追加します", listOf(add, broken))
        val a = chat.addTool(t, m, "add_event", """{"title":"歯医者"}""", ToolState.Waiting)
        chat.updateTool(a, ToolState.Running, null)
        chat.updateTool(a, ToolState.Done, """{"ok":true}""")
        val b = chat.addTool(t, m, "add_event", "null", ToolState.Rejected)
        chat.updateTool(b, ToolState.Rejected, """{"ok":false}""")
        chat.endTurn(t, TurnEnd.Completed("追加しました", true))
        reopen()
        assertEquals(0, chat.recover())
        val r = chat.turns(c).single()
        assertEquals("追加して", r.user)
        assertEquals(StepRecord("追加します", listOf(add, broken), listOf(ToolReply("add_event", """{"ok":true}"""), ToolReply("add_event", """{"ok":false}""")), true), r.steps.single())
        assertEquals(TurnEnd.Completed("追加しました", true), r.end)
        assertEquals(listOf(ToolState.Done, ToolState.Rejected), chat.shown(c).single().steps.single().second.map { it.state })
        assertTrue(chat.conversations().single().title.let { it.startsWith("歯医者") && it.length == 31 })
    }

    @Test fun 実行中に落ちたら不明とし承認待ちは実行していないとする() = runBlocking {
        val c = chat.createConversation("a")
        val t = chat.beginTurn(c, "追加して")
        val m = chat.addCalls(t, "", listOf(add, add))
        chat.addTool(t, m, "add_event", "{}", ToolState.Running)
        chat.addTool(t, m, "add_event", "{}", ToolState.Waiting)
        reopen()
        assertEquals(1, chat.recover())
        assertEquals(TurnEnd.Cancelled(CancelReason.AppClosed, ""), chat.turns(c).single().end)
        assertEquals(listOf(ToolState.Unknown, ToolState.Rejected), chat.shown(c).single().steps.single().second.map { it.state })
        assertTrue("不明" in chat.turns(c).single().steps.single().replies.first()!!.json)
        // 次の会話の材料にしても、呼び出しと結果の数が合う
        val seed = chat.turns(c).single().toSeed()
        assertEquals(2, seed.filterIsInstance<SeedMessage.Tools>().single().replies.size)
    }

    @Test fun 会話を消すと中身も消えほかの会話とメモは残る() = runBlocking {
        val a = chat.createConversation("a"); val b = chat.createConversation("b")
        for (c in listOf(a, b)) chat.endTurn(chat.beginTurn(c, "x$c"), TurnEnd.Completed("y", false))
        notes.save("題", "本文")
        chat.deleteConversation(a)
        assertTrue(chat.turns(a).isEmpty())
        assertEquals("x$b", chat.turns(b).single().user)
        assertEquals(1, db.read { query("SELECT count(*) FROM turn") { it.getLong(0) } }.single())
        assertEquals(1, notes.all().size)
    }

    @Test fun 失敗したら途中までの書き込みを残さない() = runBlocking {
        val c = chat.createConversation("a")
        assertFails { db.write { run("INSERT INTO turn(conversation_id, state, started_at) VALUES (?,'running',1)", c); error("x") } }
        assertTrue(chat.turns(c).isEmpty())
        assertFails { chat.beginTurn(999, "ない会話") }
        assertTrue(chat.turns(999).isEmpty())
    }

    @Test fun 終わりの種類と要約と記録() = runBlocking {
        val c = chat.createConversation("a")
        val ends = listOf(TurnEnd.Failed(FailReason.CallLimit, "途中"), TurnEnd.Cancelled(CancelReason.Overheat, ""))
        for (e in ends) chat.endTurn(chat.beginTurn(c, "u"), e)
        assertEquals(ends, chat.turns(c).map { it.end })
        assertEquals(null, chat.summary(c))
        chat.saveSummary(c, Summary("要約", 2)); reopen()
        assertEquals(Summary("要約", 2), chat.summary(c))
        chat.logGeneration("E2B", GenStats(1, 2, 3), "Complete", null, 10, null)
    }

    @Test fun 同時に書いても混ざらない() = runBlocking {
        val c = chat.createConversation("a")
        (1..20).map { i -> async { chat.beginTurn(c, "$i").also { chat.endTurn(it, TurnEnd.Completed("r$i", false)) } } }.awaitAll()
        assertTrue(chat.turns(c).size == 20 && chat.turns(c).all { (it.end as TurnEnd.Completed).text == "r${it.user}" })
    }

    @Test fun メモの検索() = runBlocking {
        notes.save("合宿の予定", "3月14日 集合 7:45 駅前"); notes.save("買い物", "牛乳と卵 100%ジュース"); notes.save("合宿の持ち物", "寝袋、\"懐中電灯\"")
        suspend fun titles(vararg w: String) = notes.search(w.toList(), 5).notes.map { it.title }
        assertEquals(listOf("合宿の持ち物", "合宿の予定"), titles("合宿"))
        assertEquals(listOf("合宿の予定", "合宿の持ち物"), titles("合宿", "集合"))
        assertEquals(listOf("合宿の持ち物"), titles("懐中電灯"))
        assertEquals(listOf("合宿の持ち物"), titles("\"懐中"))
        assertEquals(listOf("買い物"), titles("0%"))
        assertEquals(emptyList(), titles("_"))
        assertEquals(emptyList(), titles("OR NOT *"))
        assertEquals(NoteHits(notes.search(listOf("合宿"), 1).notes, 2), notes.search(listOf("合宿"), 1))
        notes.delete(notes.search(listOf("懐中電灯"), 1).notes.single().id)
        assertEquals(emptyList(), titles("懐中電灯"))
        assertEquals(listOf("合宿の予定"), titles("合宿"))
    }

    @Test fun ツールから保存して検索できる() = runBlocking {
        val tools = NoteTools(notes); val gate = ToolGate(ToolRegistry(listOf(tools.search, tools.save)))
        suspend fun use(name: String, args: Map<String, String>): ToolResult {
            val v = assertIs<Verdict.Run>(gate.check(RawToolCall(name, buildJsonObject { args.forEach { (k, x) -> put(k, JsonPrimitive(x)) } })))
            return v.tool.execute(v.args)
        }
        use("save_note", mapOf("title" to "鍵", "text" to "棚の上"))
        assertTrue("棚の上" in use("search_notes", mapOf("query" to "鍵の場所")).toModelJson(400))
    }

    @Test fun 添付と考えた内容と出典が残り会話と一緒に消える() = runBlocking {
        val c = chat.createConversation("a")
        val files = listOf(FileRef("a.jpg", FileKind.Image, "/x/a"), FileRef("b.pdf", FileKind.Text, "/x/b", "冒頭", 9000))
        val t = chat.beginTurn(c, "見て", files)
        val m = chat.addCalls(t, "", listOf(add))
        chat.updateTool(chat.addTool(t, m, "read_page", "{}", ToolState.Running), ToolState.Done, "{}", "題\nhttps://e.com/")
        chat.saveThought(t, "考えた"); chat.endTurn(t, TurnEnd.Completed("はい", false))
        chat.endTurn(chat.beginTurn(c, "次"), TurnEnd.Completed("はい", false))
        reopen()
        assertEquals(files, chat.turns(c).first().files); assertEquals(emptyList(), chat.turns(c).last().files)
        val shown = chat.shown(c).first()
        assertEquals("考えた", shown.thought); assertEquals(files, shown.files)
        assertEquals("題\nhttps://e.com/", shown.steps.single().second.single().source)
        assertEquals(files, chat.files(c)); assertEquals(setOf("/x/a", "/x/b"), chat.filePaths())
        chat.deleteConversation(c)
        assertEquals(emptySet(), chat.filePaths())
    }

    @Test fun 前の版のデータを引き継ぐ() = runBlocking {
        val c = chat.createConversation("前から")
        chat.endTurn(chat.beginTurn(c, "u"), TurnEnd.Completed("r", false))
        db.close()
        // 版1の形に戻す
        val added = listOf("TABLE attachment", "TRIGGER note_changed", "TABLE memory", "TABLE prompt").map { "DROP $it" } +
            listOf("folder_id", "assistant_id", "collection_id", "head", "pinned", "temporary").map { "ALTER TABLE conversation DROP COLUMN $it" } +
            listOf("parent", "model", "summary", "thought").map { "ALTER TABLE turn DROP COLUMN $it" } +
            listOf("DROP TABLE assistant", "DROP TABLE collection_file", "DROP TABLE collection", "DROP TABLE folder", "ALTER TABLE tool_run DROP COLUMN source",
                "UPDATE conversation SET summary='前の要約', summary_until=1", "PRAGMA user_version=1")
        androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(path).let { d ->
            for (q in added) d.prepare(q).use { it.step() }
            d.close()
        }
        db = Db(path)
        assertEquals(TurnEnd.Completed("r", false), chat.turns(c).single().end)
        chat.beginTurn(c, "v", listOf(FileRef("a", FileKind.Image, "/x")))
        assertEquals(1, chat.files(c).size)
        assertEquals(Summary("前の要約", 1), chat.summary(c))
        reopen(); assertEquals(listOf("u", "v"), chat.turns(c).map { it.user })
    }

    private suspend fun say(c: Long, text: String, reply: String, from: ChatStore.From = ChatStore.From.Head, model: String = "m"): Long =
        chat.writer(model, from).beginTurn(c, text).also { chat.endTurn(it, TurnEnd.Completed(reply, false)) }
    private suspend fun replies(c: Long) = chat.turns(c).map { (it.end as TurnEnd.Completed).text }

    @Test fun 作り直すと枝分かれし行き来しても続きが残る() = runBlocking {
        val c = chat.createConversation("a")
        val a = say(c, "一", "A"); val b = say(c, "二", "B"); chat.saveSummary(c, Summary("要約B", b))
        say(c, "三", "C")
        val b2 = say(c, "二", "B2", ChatStore.From.Replace(b), "n")
        assertEquals(listOf("A", "B2"), replies(c)); assertEquals(null, chat.summary(c))
        assertEquals(listOf(listOf(a), listOf(b, b2)), chat.shown(c).map { it.versions }); assertEquals("n", chat.shown(c).last().model)
        say(c, "四", "D"); assertEquals(listOf("A", "B2", "D"), replies(c))
        chat.select(c, b); assertEquals(listOf("A", "B", "C"), replies(c)); assertEquals("要約B", chat.summary(c)?.text)
        val a2 = say(c, "一改", "A2", ChatStore.From.Replace(a)); assertEquals(listOf("A2"), replies(c))
        reopen(); chat.select(c, a); assertEquals(listOf("A", "B2", "D"), replies(c))
        assertEquals(listOf(a, a2), chat.shown(c).first().versions)
        assertFails { say(c, "x", "y", ChatStore.From.Replace(999)) }; assertEquals(listOf("A", "B2", "D"), replies(c))
    }

    @Test fun 途中までを別の会話に写す() = runBlocking {
        val c = chat.createConversation("元")
        val t = chat.beginTurn(c, "見て", listOf(FileRef("a.jpg", FileKind.Image, "/x/a")))
        val m = chat.addCalls(t, "", listOf(add)); chat.updateTool(chat.addTool(t, m, "add_event", "{}", ToolState.Running), ToolState.Done, "{}", "題\nhttps://e.com/")
        chat.endTurn(t, TurnEnd.Completed("はい", false)); say(c, "次", "後")
        val f = chat.fork(c, t)
        assertEquals(chat.turns(c).first().copy(id = 0), chat.turns(f).single().copy(id = 0)); assertEquals("題\nhttps://e.com/", chat.shown(f).single().steps.single().second.single().source)
        say(f, "別", "別の"); assertEquals(listOf("はい", "後"), replies(c)); assertEquals(listOf("はい", "別の"), replies(f))
        chat.deleteConversation(c); assertEquals(setOf("/x/a"), chat.filePaths()); assertEquals(2, chat.turns(f).size)
        assertEquals("元（枝分かれ）", chat.conversations().single().title)
    }

    @Test fun 会話を探し固定しフォルダーに入れる() = runBlocking {
        val lib = Library(db) { clock++ }
        val a = chat.createConversation("旅行"); val b = chat.createConversation("買い物"); val t = chat.createConversation("秘密", temporary = true)
        say(a, "京都の宿", "100%おすすめ"); say(b, "牛乳", "はい"); say(t, "京都", "x")
        assertEquals(listOf(b, a), chat.conversations().map { it.id }); assertEquals(listOf(a), chat.conversations("京都　旅行").map { it.id })
        assertEquals(listOf(a), chat.conversations("0%").map { it.id }); assertEquals(emptyList(), chat.conversations("京都 牛乳"))
        chat.pin(a, true); assertEquals(a, chat.conversations().first().id)
        val f = lib.addFolder("私用"); chat.move(a, f); assertEquals(f, chat.conversation(a)!!.folder); lib.deleteFolder(f); assertEquals(null, chat.conversation(a)!!.folder)
        chat.rename(a, " 京都 "); assertEquals("京都", chat.conversation(a)!!.title)
        assertEquals(0, chat.forgetTemporary(except = t)); assertEquals(1, chat.forgetTemporary()); assertEquals(null, chat.conversation(t))
        reopen(); assertTrue(File(path).readBytes().decodeToString().let { "秘密" !in it && "牛乳" in it })
    }

    @Test fun アシスタントと資料集と定型文と記憶() = runBlocking {
        val lib = Library(db) { clock++ }
        val k = lib.addCollection("規約"); assertTrue(lib.addFile(k, FileRef("a.txt", FileKind.Text, "/k/a", "", 900)))
        assertEquals(false, lib.addFile(k, FileRef("b.txt", FileKind.Text, "/k/b", "", 1_000_000))); assertEquals(Collection(k, "規約", 1, 900), lib.collections().single())
        assertEquals(setOf("/k/a"), chat.filePaths()); assertTrue(lib.files(k).single().ref.long)
        val s = lib.save(Assistant(0, "先生", "やさしく", "e2b", web = true, deep = null, collection = k)); val c = chat.createConversation("a", assistant = s, collection = k)
        assertEquals(Assistant(s, "先生", "やさしく", "e2b", true, null, k), lib.assistant(s)); lib.save(lib.assistant(s)!!.copy(name = "教師")); assertEquals("教師", lib.assistants().single().name)
        lib.deleteCollection(k); assertEquals(null, lib.assistant(s)!!.collection); lib.deleteAssistant(s); assertEquals(null, chat.conversation(c)!!.let { it.assistant ?: it.collection })
        assertTrue(lib.save(SavedPrompt(0, "/要約 する", "", "本文"))); assertEquals("要約-する", lib.prompts().single().command)
        assertEquals(false, lib.save(SavedPrompt(0, "要約-する", "", "x"))); assertEquals(false, lib.save(SavedPrompt(0, " / ", "", "x")))
        val m = lib.remember("辛い物が苦手", false); assertEquals(m, lib.remember("辛い物が苦手", true)); lib.update(Memory(m, "甘い物が好き", true)); assertEquals(Memory(m, "甘い物が好き", true), lib.memories().single())
    }

    @Test fun メモを直すと検索にも反映される() = runBlocking {
        val id = notes.save("鍵の場所", "玄関の棚"); notes.update(id, "鍵の場所", "机の引き出し")
        assertEquals(0, notes.search(listOf("玄関の棚"), 5).total); assertEquals(id, notes.search(listOf("引き出し"), 5).notes.single().id)
    }

    @Test fun 書き出して取り込むと枝も考えた内容も戻る() = runBlocking {
        val c = chat.createConversation("題"); val a = say(c, "一", "A"); val b = say(c, "二", "B"); say(c, "二", "B2", ChatStore.From.Replace(b)); say(c, "二改", "B3", ChatStore.From.Replace(b)); chat.select(c, b)
        chat.createConversation("残さない", temporary = true); chat.pin(c, true)
        val files = ChatFiles(chat) { clock++ }; val json = files.export()
        assertTrue("残さない" !in json && json.split("\"role\":\"user\"").size == 4) // 同じ発言は1つにまとまる
        assertEquals(ChatFiles.Result(1, 0), files.import(json))
        val n = chat.conversations().first { it.id != c }.also { assertTrue(it.pinned && it.title == "題") }.id
        assertEquals(listOf("A", "B"), replies(n)); assertEquals(3, chat.shown(n).last().versions.size); assertEquals(1, chat.shown(n).first().versions.size)
    }

    @Test fun OpenWebUIと古い形の会話を取り込む() = runBlocking {
        val files = ChatFiles(chat) { 5000 }
        val owui = """[{"id":"x","title":"外の会話","chat":{"title":"t","history":{"currentId":"4","messages":{
            "1":{"id":"1","parentId":null,"childrenIds":["2","3"],"role":"user","content":"問い","timestamp":1700000000},
            "2":{"id":"2","parentId":"1","childrenIds":[],"role":"assistant","content":"答え1","model":"gemma","timestamp":1700000001},
            "3":{"id":"3","parentId":"1","childrenIds":["4"],"role":"assistant","content":"<details type=\"reasoning\" done=\"true\"><summary>Thought</summary>\n&gt; 考え\n</details>\n答え2"},
            "4":{"id":"4","parentId":"3","childrenIds":[],"role":"user","content":[{"type":"text","text":"続き"}]}}}},"pinned":false,"updated_at":1700000009},
            {"title":"こわれ","chat":{"history":{"messages":{"a":{"parentId":"b","role":"user","content":"x"},"b":{"parentId":"a","role":"user","content":"y"}}}}}, 3]"""
        assertEquals(ChatFiles.Result(1, 2), files.import(owui))
        val c = chat.conversations().single(); assertEquals("外の会話", c.title); assertEquals(1700000009000, c.updatedAt)
        val shown = chat.shown(c.id); assertEquals(listOf("問い", "続き"), shown.map { it.user }); assertEquals("答え2", shown[0].end!!.text); assertEquals("> 考え", shown[0].thought)
        assertEquals(2, shown[0].versions.size); assertIs<TurnEnd.Cancelled>(shown[1].end)
        files.import("""{"title":"古い","messages":[{"role":"system","content":"s"},{"role":"user","content":"a"},{"role":"assistant","content":"b"}]}""")
        assertEquals("b", replies(chat.conversations().first { it.title == "古い" }.id).single())
        for (bad in listOf("こわれた", "[]", "3", "{}")) assertTrue(runCatching { files.import(bad) }.exceptionOrNull() is IllegalArgumentException, bad)
    }
}

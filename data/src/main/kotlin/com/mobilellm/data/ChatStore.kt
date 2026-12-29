package com.mobilellm.data

import androidx.sqlite.SQLiteStatement
import com.mobilellm.core.CancelReason
import com.mobilellm.core.ConversationStore
import com.mobilellm.core.FailReason
import com.mobilellm.core.FileKind
import com.mobilellm.core.FileRef
import com.mobilellm.core.GenStats
import com.mobilellm.core.HistorySource
import com.mobilellm.core.RawToolCall
import com.mobilellm.core.StepRecord
import com.mobilellm.core.Summary
import com.mobilellm.core.ToolReply
import com.mobilellm.core.ToolResult
import com.mobilellm.core.ToolState
import com.mobilellm.core.TurnEnd
import com.mobilellm.core.TurnRecord
import com.mobilellm.core.toModelJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class ConversationInfo(
    val id: Long, val title: String, val updatedAt: Long,
    val pinned: Boolean = false, val folder: Long? = null, val assistant: Long? = null, val collection: Long? = null, val temporary: Boolean = false,
)
/** [source] は、読んだページの「題名、改行、URL」。 */
data class ToolRow(val name: String, val args: String, val state: ToolState, val source: String? = null)

/** 画面に出す1回分の依頼。[steps] は、ツールを呼んだ返答の文章と、実際の実行記録。 */
data class ShownTurn(
    val user: String, val steps: List<Pair<String, List<ToolRow>>>, val end: TurnEnd?,
    val files: List<FileRef> = emptyList(), val thought: String? = null,
    val id: Long = 0, val model: String? = null,
    /** 同じ所から枝分かれした依頼の番号。古い順で、この依頼も含む。 */
    val versions: List<Long> = listOf(id),
)

/** 会話の正本。 */
class ChatStore(private val db: Db, private val now: () -> Long = System::currentTimeMillis) : ConversationStore, HistorySource {

    /** 起動時に呼ぶ。前回、途中で落ちた依頼を閉じる。実行中だったツールは、済んだかどうか分からない。 */
    suspend fun recover(): Int = db.write {
        val open = query("SELECT id FROM turn WHERE state='running'") { it.getLong(0) }
        for (id in open) {
            sweep(id)
            run("UPDATE turn SET state='cancelled', end_reason=?, ended_at=? WHERE id=?", CancelReason.AppClosed.name, now(), id)
        }
        open.size
    }

    /** 残さない会話は含めない。[words] があれば、題名か本文にすべての語を含むものだけを返す。 */
    suspend fun conversations(words: String = ""): List<ConversationInfo> = db.read {
        val parts = words.split(Regex("[\\s\u3000]+")).filter { it.isNotEmpty() }.take(5).map { "%" + it.replace(Regex("[%_\\\\]")) { m -> "\\" + m.value } + "%" }
        val match = parts.joinToString("") {
            " AND (c.title LIKE ? ESCAPE '\\' OR EXISTS (SELECT 1 FROM message m JOIN turn t ON t.id=m.turn_id WHERE t.conversation_id=c.id AND m.text LIKE ? ESCAPE '\\'))"
        }
        query("$INFO WHERE c.temporary=0$match ORDER BY c.pinned DESC, c.updated_at DESC, c.id DESC", *parts.flatMap { listOf(it, it) }.toTypedArray(), map = ::info)
    }

    suspend fun conversation(id: Long): ConversationInfo? = db.read { query("$INFO WHERE c.id=?", id, map = ::info).firstOrNull() }

    private fun info(s: SQLiteStatement) = ConversationInfo(s.getLong(0), s.getText(1), s.getLong(2), s.getLong(3) == 1L, s.long(4), s.long(5), s.long(6), s.getLong(7) == 1L)

    suspend fun rename(id: Long, title: String) = db.write { run("UPDATE conversation SET title=? WHERE id=?", title.trim().ifEmpty { "無題" }.take(80), id) }
    suspend fun pin(id: Long, on: Boolean) = db.write { run("UPDATE conversation SET pinned=? WHERE id=?", on, id) }
    suspend fun move(id: Long, folder: Long?) = db.write { run("UPDATE conversation SET folder_id=? WHERE id=?", folder, id) }
    suspend fun assign(id: Long, assistant: Long?, collection: Long?) = db.write { run("UPDATE conversation SET assistant_id=?, collection_id=? WHERE id=?", assistant, collection, id) }

    /** 残さない会話を、残すことにする。 */
    suspend fun keep(id: Long) = db.write { run("UPDATE conversation SET temporary=0 WHERE id=?", id) }

    /** 残さない会話をすべて消す。 */
    suspend fun forgetTemporary(except: Long? = null): Int {
        val n = db.write {
            val ids = query("SELECT id FROM conversation WHERE temporary=1 AND id IS NOT ?", except) { it.getLong(0) }
            for (id in ids) run("DELETE FROM conversation WHERE id=?", id)
            ids.size
        }
        if (n > 0) db.wipe()
        return n
    }

    suspend fun createConversation(firstText: String, temporary: Boolean = false, assistant: Long? = null, collection: Long? = null, folder: Long? = null): Long = db.write {
        val title = firstText.lineSequence().first { it.isNotBlank() }.trim().let { if (it.length > 30) it.take(30) + "…" else it }
        insert("INSERT INTO conversation(title, created_at, updated_at, temporary, assistant_id, collection_id, folder_id) VALUES (?,?,?,?,?,?,?)", title, now(), now(), temporary, assistant, collection, folder)
    }

    suspend fun deleteConversation(id: Long) = db.write { run("DELETE FROM conversation WHERE id=?", id) }

    override suspend fun beginTurn(conversationId: Long, userText: String, files: List<FileRef>): Long =
        db.write { begin(conversationId, query("SELECT head FROM conversation WHERE id=?", conversationId) { it.long(0) }.firstOrNull(), userText, files, null) }

    private fun Db.Session.begin(conversationId: Long, parent: Long?, userText: String, files: List<FileRef>, model: String?): Long {
        val turn = insert("INSERT INTO turn(conversation_id, state, started_at, parent, model) VALUES (?,'running',?,?,?)", conversationId, now(), parent, model)
        run("INSERT INTO message(turn_id, role, text, created_at) VALUES (?,'user',?,?)", turn, userText, now())
        attach(turn, files)
        run("UPDATE conversation SET updated_at=?, head=? WHERE id=?", now(), turn, conversationId)
        return turn
    }

    private fun Db.Session.attach(turn: Long, files: List<FileRef>) {
        for (f in files) run("INSERT INTO attachment(turn_id, kind, name, path, excerpt, chars) VALUES (?,?,?,?,?,?)", turn, f.kind.name.lowercase(), f.name, f.path, f.excerpt, f.chars)
    }

    /** 作り直しや書き直しのとき、どこから続けるかを指定する。[turn] の代わりになる枝を作るなら [Replace] を渡す。 */
    sealed interface From { data object Head : From; data class Replace(val turn: Long) : From }

    /** 使うモデルと、続ける場所を決めた書き込み口。枝を移すのは依頼を記録する時なので、その前に失敗しても会話は変わらない。 */
    fun writer(model: String, from: From = From.Head): ConversationStore = object : ConversationStore by this@ChatStore {
        override suspend fun beginTurn(conversationId: Long, userText: String, files: List<FileRef>): Long = db.write {
            val parent = when (from) {
                From.Head -> query("SELECT head FROM conversation WHERE id=?", conversationId) { it.long(0) }.firstOrNull()
                is From.Replace -> query("SELECT parent FROM turn WHERE id=? AND conversation_id=?", from.turn, conversationId) { Pair(it.long(0), 0) }.single().first
            }
            begin(conversationId, parent, userText, files, model)
        }
    }

    /** [turn] を通る枝に移る。その先は、いちばん新しいものをたどる。 */
    suspend fun select(conversationId: Long, turn: Long) = db.write {
        val children = query("SELECT id, parent FROM turn WHERE conversation_id=? ORDER BY id", conversationId) { it.getLong(0) to it.long(1) }.groupBy({ it.second }, { it.first })
        var at = turn
        while (true) at = children[at]?.last() ?: break
        run("UPDATE conversation SET head=? WHERE id=?", at, conversationId)
    }

    /** 最初から [turn] までを、新しい会話に写す。元の会話は変えない。 */
    suspend fun fork(conversationId: Long, turn: Long): Long = db.write {
        val new = insert("INSERT INTO conversation(title, created_at, updated_at, folder_id, assistant_id, collection_id, temporary) SELECT title || '（枝分かれ）', ?, ?, folder_id, assistant_id, collection_id, temporary FROM conversation WHERE id=?", now(), now(), conversationId)
        var parent: Long? = null
        for (id in path(conversationId, turn)) {
            val t = insert("INSERT INTO turn(conversation_id, state, end_reason, started_at, ended_at, thought, model, summary, parent) SELECT ?, state, end_reason, started_at, ended_at, thought, model, summary, ? FROM turn WHERE id=?", new, parent, id)
            for (m in query("SELECT id FROM message WHERE turn_id=? ORDER BY id", id) { it.getLong(0) }) {
                val copy = insert("INSERT INTO message(turn_id, role, text, calls_json, truncated, created_at) SELECT ?, role, text, calls_json, truncated, created_at FROM message WHERE id=?", t, m)
                run("INSERT INTO tool_run(message_id, name, args_json, reply, state, started_at, ended_at, source) SELECT ?, name, args_json, reply, state, started_at, ended_at, source FROM tool_run WHERE message_id=? ORDER BY id", copy, m)
            }
            run("INSERT INTO attachment(turn_id, kind, name, path, excerpt, chars) SELECT ?, kind, name, path, excerpt, chars FROM attachment WHERE turn_id=? ORDER BY id", t, id)
            parent = t
        }
        run("UPDATE conversation SET head=? WHERE id=?", parent, new)
        new
    }

    /** 最初の依頼から [last] までの番号。 */
    private fun Db.Session.path(conversationId: Long, last: Long?): List<Long> {
        val parents = query("SELECT id, parent FROM turn WHERE conversation_id=?", conversationId) { it.getLong(0) to it.long(1) }.toMap()
        return generateSequence(last?.takeIf { it in parents }) { parents[it] }.toList().asReversed()
    }

    private fun Db.Session.path(conversationId: Long) = path(conversationId, query("SELECT head FROM conversation WHERE id=?", conversationId) { it.long(0) }.firstOrNull())

    override suspend fun addCalls(turnId: Long, text: String, calls: List<RawToolCall>): Long = db.write {
        insert("INSERT INTO message(turn_id, role, text, calls_json, created_at) VALUES (?,'model',?,?,?)", turnId, text, encode(calls), now())
    }

    override suspend fun addTool(turnId: Long, messageId: Long, name: String, args: String, state: ToolState): Long = db.write {
        insert("INSERT INTO tool_run(message_id, name, args_json, state, started_at) VALUES (?,?,?,?,?)", messageId, name, args, state.column, now())
    }

    override suspend fun updateTool(toolId: Long, state: ToolState, reply: String?, source: String?) = db.write {
        run("UPDATE tool_run SET state=?, reply=?, source=?, ended_at=? WHERE id=?", state.column, reply, source, now().takeIf { state != ToolState.Running }, toolId)
    }

    override suspend fun saveThought(turnId: Long, text: String) = db.write { run("UPDATE turn SET thought=? WHERE id=?", text, turnId) }

    /** いま見ている枝に添えたファイルを、古い順に返す。 */
    suspend fun files(conversationId: Long): List<FileRef> = db.read { attachments(conversationId).let { all -> path(conversationId).flatMap { all[it].orEmpty() } } }

    /** [turn] より前の依頼に添えたファイル。 */
    suspend fun filesBefore(conversationId: Long, turn: Long): List<FileRef> = db.read { attachments(conversationId).let { all -> path(conversationId, turn).dropLast(1).flatMap { all[it].orEmpty() } } }

    /** どこかの会話が使っているファイル。これ以外は消してよい。 */
    suspend fun filePaths(): Set<String> = db.read { query("SELECT path FROM attachment UNION SELECT path FROM collection_file") { it.getText(0) }.toSet() }

    private fun Db.Session.attachments(conversationId: Long): Map<Long, List<FileRef>> =
        query("SELECT a.turn_id, a.kind, a.name, a.path, a.excerpt, a.chars FROM attachment a JOIN turn t ON t.id=a.turn_id WHERE t.conversation_id=? ORDER BY a.id", conversationId) {
            it.getLong(0) to FileRef(it.getText(2), if (it.getText(1) == "image") FileKind.Image else FileKind.Text, it.getText(3), it.getText(4), it.getLong(5).toInt())
        }.groupBy({ it.first }, { it.second })

    override suspend fun endTurn(turnId: Long, end: TurnEnd) = db.write {
        sweep(turnId)
        if (end.text.isNotEmpty()) run(
            "INSERT INTO message(turn_id, role, text, truncated, created_at) VALUES (?,'model',?,?,?)",
            turnId, end.text, (end as? TurnEnd.Completed)?.truncated == true, now())
        val (state, reason) = when (end) {
            is TurnEnd.Completed -> "completed" to null
            is TurnEnd.Failed -> "failed" to end.reason.name
            is TurnEnd.Cancelled -> "cancelled" to end.reason.name
        }
        run("UPDATE turn SET state=?, end_reason=?, ended_at=? WHERE id=?", state, reason, now(), turnId)
    }

    /** 終わったはずの依頼に、進行中の記録を残さない。 */
    private fun Db.Session.sweep(turnId: Long) {
        for ((from, to) in listOf("running" to "unknown", "waiting" to "rejected")) run(
            "UPDATE tool_run SET state=?, ended_at=? WHERE state=? AND message_id IN (SELECT id FROM message WHERE turn_id=?)", to, now(), from, turnId)
    }

    override suspend fun turns(conversationId: Long): List<TurnRecord> = db.read {
        onPath(conversationId).map { t ->
            TurnRecord(t.id, t.user, t.steps.map { s ->
                StepRecord(s.text, s.calls, s.calls.indices.map { i -> s.tools.getOrNull(i)?.modelReply(s.calls[i].name) },
                    ran = s.tools.any { it.row.state in RAN })
            }, t.end, t.files)
        }
    }

    suspend fun shown(conversationId: Long): List<ShownTurn> = db.read {
        val all = load(conversationId)
        val same = all.values.groupBy({ it.parent }, { it.id })
        path(conversationId).map { all.getValue(it) }.map { it.show(same.getValue(it.parent)) }
    }

    /** 枝も含めたすべての依頼。書き出しに使う。[ShownTurn.id] から親を引く表と、いまの先端を添える。 */
    internal suspend fun everything(conversationId: Long): Triple<List<ShownTurn>, Map<Long, Long?>, Long?> = db.read {
        val all = load(conversationId)
        Triple(all.values.map { it.show(listOf(it.id)) }, all.mapValues { it.value.parent }, path(conversationId).lastOrNull())
    }

    /** ほかから取り込んだ1回分のやり取り。[parent] は、一緒に取り込む並びの中の位置。 */
    class Imported(val parent: Int?, val user: String, val reply: String?, val thought: String?, val model: String?, val at: Long)

    /** [head] は、開いたときに見せる枝の先端の位置。 */
    suspend fun import(title: String, turns: List<Imported>, head: Int, pinned: Boolean, createdAt: Long, updatedAt: Long): Long = db.write {
        val c = insert("INSERT INTO conversation(title, created_at, updated_at, pinned) VALUES (?,?,?,?)", title.ifBlank { "無題" }.take(80), createdAt, updatedAt, pinned)
        val ids = ArrayList<Long>()
        for (t in turns) {
            val id = insert("INSERT INTO turn(conversation_id, state, end_reason, started_at, ended_at, thought, model, parent) VALUES (?,?,?,?,?,?,?,?)",
                c, if (t.reply == null) "cancelled" else "completed", CancelReason.User.name.takeIf { t.reply == null }, t.at, t.at, t.thought, t.model, t.parent?.let { ids[it] })
            run("INSERT INTO message(turn_id, role, text, created_at) VALUES (?,'user',?,?)", id, t.user, t.at)
            if (!t.reply.isNullOrEmpty()) run("INSERT INTO message(turn_id, role, text, created_at) VALUES (?,'model',?,?)", id, t.reply, t.at)
            ids += id
        }
        run("UPDATE conversation SET head=? WHERE id=?", ids.getOrNull(head), c)
        c
    }

    /** いま見ている枝の、いちばん新しい要約。 */
    override suspend fun summary(conversationId: Long): Summary? = db.read {
        val made = query("SELECT id, summary FROM turn WHERE conversation_id=? AND summary IS NOT NULL", conversationId) { it.getLong(0) to it.getText(1) }.toMap()
        path(conversationId).lastOrNull { it in made }?.let { Summary(made.getValue(it), it) }
    }

    override suspend fun saveSummary(conversationId: Long, summary: Summary) = db.write {
        run("UPDATE turn SET summary=? WHERE id=? AND conversation_id=?", summary.text, summary.until, conversationId)
    }

    /** 速度と不具合の調査用。本文は入れない。古いものから消す。 */
    suspend fun logGeneration(model: String, stats: GenStats, stop: String, firstMs: Long?, totalMs: Long, headroom: Float?) = db.write {
        run("INSERT INTO gen_log(at, model, input_tokens, output_tokens, context_tokens, first_token_ms, total_ms, headroom, stop_reason) VALUES (?,?,?,?,?,?,?,?,?)",
            now(), model, stats.inputTokens, stats.outputTokens, stats.contextTokens, firstMs, totalMs, headroom?.toDouble(), stop)
        run("DELETE FROM gen_log WHERE id <= (SELECT max(id) FROM gen_log) - 5000")
    }

    private class Tool(val row: ToolRow, val reply: String?) {
        fun modelReply(name: String): ToolReply? {
            val json = reply ?: if (row.state == ToolState.Unknown)
                ToolResult.Fail("中断したため結果が不明です。実行済みかもしれません。").toModelJson(200) else return null
            return ToolReply(name, json)
        }
    }
    private class Step(val id: Long, val text: String, val calls: List<RawToolCall>) { val tools = mutableListOf<Tool>() }
    private class Turn(val id: Long, val state: String, val reason: String?, val thought: String?, val files: List<FileRef>, val parent: Long?, val model: String?) {
        fun show(versions: List<Long>) = ShownTurn(user, steps.map { s -> s.text to s.tools.map { it.row } }, end, files, thought, id, model, versions)

        var user = ""
        val steps = mutableListOf<Step>()
        var last = ""
        var truncated = false
        val end: TurnEnd? get() = when (state) {
            "completed" -> TurnEnd.Completed(last, truncated)
            "failed" -> TurnEnd.Failed(enumValues<FailReason>().firstOrNull { it.name == reason } ?: FailReason.Internal, last)
            "cancelled" -> TurnEnd.Cancelled(enumValues<CancelReason>().firstOrNull { it.name == reason } ?: CancelReason.User, last)
            else -> null
        }
    }

    private fun Db.Session.onPath(conversationId: Long): List<Turn> = load(conversationId).let { all -> path(conversationId).map(all::getValue) }

    private fun Db.Session.load(conversationId: Long): Map<Long, Turn> {
        val files = attachments(conversationId)
        val turns = query("SELECT id, state, end_reason, thought, parent, model FROM turn WHERE conversation_id=? ORDER BY id", conversationId) {
            Turn(it.getLong(0), it.getText(1), if (it.isNull(2)) null else it.getText(2), if (it.isNull(3)) null else it.getText(3), files[it.getLong(0)].orEmpty(), it.long(4), if (it.isNull(5)) null else it.getText(5))
        }.associateBy { it.id }
        val steps = HashMap<Long, Step>()
        query("SELECT m.id, m.turn_id, m.role, m.text, m.calls_json, m.truncated FROM message m JOIN turn t ON t.id=m.turn_id WHERE t.conversation_id=? ORDER BY m.id", conversationId) {
            val turn = turns.getValue(it.getLong(1))
            when {
                it.getText(2) == "user" -> turn.user = it.getText(3)
                !it.isNull(4) -> Step(it.getLong(0), it.getText(3), decode(it.getText(4))).also { s -> turn.steps += s; steps[s.id] = s }
                else -> { turn.last = it.getText(3); turn.truncated = it.getLong(5) == 1L }
            }
        }
        query("SELECT r.message_id, r.name, r.args_json, r.state, r.reply, r.source FROM tool_run r JOIN message m ON m.id=r.message_id JOIN turn t ON t.id=m.turn_id WHERE t.conversation_id=? ORDER BY r.id", conversationId) {
            steps[it.getLong(0)]?.tools?.add(Tool(
                ToolRow(it.getText(1), it.getText(2), ToolState.entries.first { s -> s.column == it.getText(3) }, if (it.isNull(5)) null else it.getText(5)),
                if (it.isNull(4)) null else it.getText(4)))
        }
        return turns
    }

    private companion object {
        const val INFO = "SELECT c.id, c.title, c.updated_at, c.pinned, c.folder_id, c.assistant_id, c.collection_id, c.temporary FROM conversation c"
        val RAN = setOf(ToolState.Running, ToolState.Done, ToolState.Unknown)
        val ToolState.column get() = name.lowercase()

        fun encode(calls: List<RawToolCall>) = JsonArray(calls.map {
            buildJsonObject { put("name", it.name); put("args", it.args ?: JsonNull) }
        }).toString()

        fun decode(json: String) = Json.parseToJsonElement(json).jsonArray.map {
            RawToolCall(it.jsonObject.getValue("name").jsonPrimitive.content, it.jsonObject["args"] as? JsonObject)
        }
    }
}

internal fun SQLiteStatement.long(i: Int): Long? = if (isNull(i)) null else getLong(i)

package com.mobilellm.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** 1本の接続を順番に使う。始めた操作は、呼び出し側が取り消されても最後まで行う。 */
class Db(path: String) : AutoCloseable {
    private val connection: SQLiteConnection = BundledSQLiteDriver().open(path)

    init {
        // 記録してから動作するという順序を、電源が落ちても守る
        for (p in listOf("journal_mode=WAL", "synchronous=FULL", "foreign_keys=ON", "secure_delete=ON")) connection.prepare("PRAGMA $p").use { it.step() }
        val version = connection.prepare("PRAGMA user_version").use { it.step(); it.getLong(0) }
        check(version <= VERSION) { "新しい版で作られたデータです" }
        if (version < VERSION) inTransaction {
            if (version < 1) SCHEMA.forEach(connection::execSQL)
            if (version < 2) FILES_AND_THOUGHTS.forEach(connection::execSQL)
            if (version < 3) BRANCHES_AND_LIBRARY.forEach(connection::execSQL)
            connection.execSQL("PRAGMA user_version=$VERSION")
        }
    }

    internal suspend fun <T> write(block: Session.() -> T): T = withContext(NonCancellable + Dispatchers.IO) {
        synchronized(connection) { inTransaction { Session(connection).block() } }
    }

    internal suspend fun <T> read(block: Session.() -> T): T = withContext(Dispatchers.IO) {
        synchronized(connection) { Session(connection).block() }
    }

    private fun <T> inTransaction(block: () -> T): T {
        connection.execSQL("BEGIN IMMEDIATE")
        try {
            return block().also { connection.execSQL("COMMIT") }
        } catch (e: Throwable) {
            runCatching { connection.execSQL("ROLLBACK") }
            throw e
        }
    }

    /** 消した内容が、書き込みの控えのファイルにも残らないようにする。 */
    internal suspend fun wipe() = withContext(NonCancellable + Dispatchers.IO) {
        synchronized(connection) { connection.prepare("PRAGMA wal_checkpoint(TRUNCATE)").use { it.step() } }
    }

    override fun close() = synchronized(connection) { connection.close() }

    internal class Session(private val c: SQLiteConnection) {
        fun <T> query(sql: String, vararg args: Any?, map: (SQLiteStatement) -> T): List<T> = c.prepare(sql).use { s ->
            s.bindAll(args)
            buildList { while (s.step()) add(map(s)) }
        }

        fun run(sql: String, vararg args: Any?) { c.prepare(sql).use { s -> s.bindAll(args); s.step() } }

        fun insert(sql: String, vararg args: Any?): Long {
            run(sql, *args)
            return query("SELECT last_insert_rowid()") { it.getLong(0) }.single()
        }

        private fun SQLiteStatement.bindAll(args: Array<out Any?>) = args.forEachIndexed { i, a ->
            when (a) {
                null -> bindNull(i + 1)
                is String -> bindText(i + 1, a)
                is Long -> bindLong(i + 1, a)
                is Int -> bindLong(i + 1, a.toLong())
                is Boolean -> bindLong(i + 1, if (a) 1 else 0)
                is Double -> bindDouble(i + 1, a)
                else -> error("渡せない型: ${a::class}")
            }
        }
    }

    private companion object {
        const val VERSION = 3L

        /**
         * 版2に足したもの。返答の枝分かれ、会話の整理、アシスタント、資料集、定型文、記憶。
         * 要約は、どこまでの話かが枝ごとに違うので、会話ではなく依頼のほうに持たせる。
         */
        val BRANCHES_AND_LIBRARY = listOf(
            "CREATE TABLE folder (id INTEGER PRIMARY KEY, name TEXT NOT NULL)",
            "CREATE TABLE collection (id INTEGER PRIMARY KEY, name TEXT NOT NULL)",
            """CREATE TABLE collection_file (
                id INTEGER PRIMARY KEY, collection_id INTEGER NOT NULL REFERENCES collection(id) ON DELETE CASCADE,
                name TEXT NOT NULL, path TEXT NOT NULL, chars INTEGER NOT NULL)""",
            "CREATE INDEX collection_file_owner ON collection_file(collection_id)",
            """CREATE TABLE assistant (
                id INTEGER PRIMARY KEY, name TEXT NOT NULL, instructions TEXT NOT NULL,
                model TEXT, web INTEGER, deep INTEGER, collection_id INTEGER REFERENCES collection(id) ON DELETE SET NULL)""",
            "CREATE TABLE prompt (id INTEGER PRIMARY KEY, command TEXT NOT NULL UNIQUE, title TEXT NOT NULL, text TEXT NOT NULL)",
            "CREATE TABLE memory (id INTEGER PRIMARY KEY, text TEXT NOT NULL, always INTEGER NOT NULL, updated_at INTEGER NOT NULL)",
            "ALTER TABLE conversation ADD COLUMN head INTEGER",
            "ALTER TABLE conversation ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE conversation ADD COLUMN temporary INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE conversation ADD COLUMN folder_id INTEGER REFERENCES folder(id) ON DELETE SET NULL",
            "ALTER TABLE conversation ADD COLUMN assistant_id INTEGER REFERENCES assistant(id) ON DELETE SET NULL",
            "ALTER TABLE conversation ADD COLUMN collection_id INTEGER REFERENCES collection(id) ON DELETE SET NULL",
            "ALTER TABLE turn ADD COLUMN parent INTEGER",
            "ALTER TABLE turn ADD COLUMN model TEXT",
            "ALTER TABLE turn ADD COLUMN summary TEXT",
            // これまでの会話は一本道なので、1つ前の依頼を親にする
            "UPDATE turn SET parent=(SELECT max(p.id) FROM turn p WHERE p.conversation_id=turn.conversation_id AND p.id<turn.id)",
            "UPDATE conversation SET head=(SELECT max(id) FROM turn WHERE conversation_id=conversation.id)",
            """UPDATE turn SET summary=(SELECT c.summary FROM conversation c WHERE c.id=turn.conversation_id)
                WHERE id IN (SELECT c.summary_until FROM conversation c WHERE c.id=turn.conversation_id AND c.summary IS NOT NULL)""",
            """CREATE TRIGGER note_changed AFTER UPDATE OF title, text ON note BEGIN
                INSERT INTO note_fts(note_fts, rowid, title, text) VALUES ('delete', old.id, old.title, old.text);
                INSERT INTO note_fts(rowid, title, text) VALUES (new.id, new.title, new.text); END""",
        )

        /** 版1に足したもの。考えた内容、調べた先、添付ファイル。 */
        val FILES_AND_THOUGHTS = listOf(
            "ALTER TABLE turn ADD COLUMN thought TEXT",
            "ALTER TABLE tool_run ADD COLUMN source TEXT",
            """CREATE TABLE attachment (
                id INTEGER PRIMARY KEY, turn_id INTEGER NOT NULL REFERENCES turn(id) ON DELETE CASCADE,
                kind TEXT NOT NULL CHECK (kind IN ('image','text')), name TEXT NOT NULL, path TEXT NOT NULL,
                excerpt TEXT NOT NULL, chars INTEGER NOT NULL)""",
            "CREATE INDEX attachment_turn ON attachment(turn_id)",
        )
        val SCHEMA = listOf(
            """CREATE TABLE conversation (
                id INTEGER PRIMARY KEY, title TEXT NOT NULL,
                summary TEXT, summary_until INTEGER,
                created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
            """CREATE TABLE turn (
                id INTEGER PRIMARY KEY AUTOINCREMENT, conversation_id INTEGER NOT NULL REFERENCES conversation(id) ON DELETE CASCADE,
                state TEXT NOT NULL CHECK (state IN ('running','completed','failed','cancelled')), end_reason TEXT,
                started_at INTEGER NOT NULL, ended_at INTEGER)""",
            "CREATE INDEX turn_conversation ON turn(conversation_id)",
            """CREATE TABLE message (
                id INTEGER PRIMARY KEY, turn_id INTEGER NOT NULL REFERENCES turn(id) ON DELETE CASCADE,
                role TEXT NOT NULL CHECK (role IN ('user','model')),
                text TEXT NOT NULL, calls_json TEXT, truncated INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL)""",
            "CREATE INDEX message_turn ON message(turn_id)",
            """CREATE TABLE tool_run (
                id INTEGER PRIMARY KEY, message_id INTEGER NOT NULL REFERENCES message(id) ON DELETE CASCADE,
                name TEXT NOT NULL, args_json TEXT NOT NULL, reply TEXT,
                state TEXT NOT NULL CHECK (state IN ('rejected','waiting','denied','running','done','failed','unknown')),
                started_at INTEGER NOT NULL, ended_at INTEGER)""",
            "CREATE INDEX tool_run_message ON tool_run(message_id)",
            """CREATE TABLE gen_log (
                id INTEGER PRIMARY KEY, at INTEGER NOT NULL, model TEXT NOT NULL,
                input_tokens INTEGER, output_tokens INTEGER, context_tokens INTEGER,
                first_token_ms INTEGER, total_ms INTEGER, headroom REAL, stop_reason TEXT)""",
            """CREATE TABLE note (
                id INTEGER PRIMARY KEY, title TEXT NOT NULL, text TEXT NOT NULL,
                created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
            "CREATE VIRTUAL TABLE note_fts USING fts5(title, text, content='note', content_rowid='id', tokenize='trigram')",
            """CREATE TRIGGER note_added AFTER INSERT ON note BEGIN
                INSERT INTO note_fts(rowid, title, text) VALUES (new.id, new.title, new.text); END""",
            """CREATE TRIGGER note_removed AFTER DELETE ON note BEGIN
                INSERT INTO note_fts(note_fts, rowid, title, text) VALUES ('delete', old.id, old.title, old.text); END""",
        )
    }
}

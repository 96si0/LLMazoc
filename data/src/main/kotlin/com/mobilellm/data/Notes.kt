package com.mobilellm.data

import androidx.sqlite.SQLiteStatement
import com.mobilellm.core.Note
import com.mobilellm.core.NoteHits
import com.mobilellm.core.NoteStore

class Notes(private val db: Db, private val now: () -> Long = System::currentTimeMillis) : NoteStore {
    override suspend fun search(words: List<String>, limit: Int): NoteHits = db.read {
        val score = HashMap<Long, Int>()
        for (w in words) {
            // 索引は3文字単位なので、それより短い語は全件から探す
            val ids = if (w.codePointCount(0, w.length) >= 3)
                query("SELECT rowid FROM note_fts WHERE note_fts MATCH ?", "\"${w.replace("\"", "\"\"")}\"") { it.getLong(0) }
            else w.replace(Regex("[%_\\\\]")) { "\\" + it.value }.let { p ->
                query("SELECT id FROM note WHERE title LIKE ?1 ESCAPE '\\' OR text LIKE ?1 ESCAPE '\\'", "%$p%") { it.getLong(0) }
            }
            for (id in ids) score.merge(id, 1, Int::plus)
        }
        val found = score.keys.mapNotNull { id -> query("$SELECT WHERE id=?", id, map = ::note).firstOrNull() }
        NoteHits(found.sortedWith(compareByDescending<Note> { score[it.id] }.thenByDescending { it.updatedAt }.thenByDescending { it.id }).take(limit), found.size)
    }

    override suspend fun save(title: String, text: String): Long = db.write {
        insert("INSERT INTO note(title, text, created_at, updated_at) VALUES (?,?,?,?)", title, text, now(), now())
    }

    suspend fun update(id: Long, title: String, text: String) = db.write { run("UPDATE note SET title=?, text=?, updated_at=? WHERE id=?", title, text, now(), id) }

    override suspend fun all(): List<Note> = db.read { query("$SELECT ORDER BY updated_at DESC, id DESC", map = ::note) }
    override suspend fun delete(id: Long) = db.write { run("DELETE FROM note WHERE id=?", id) }

    private fun note(s: SQLiteStatement) = Note(s.getLong(0), s.getText(1), s.getText(2), s.getLong(3))
    private companion object { const val SELECT = "SELECT id, title, text, updated_at FROM note" }
}

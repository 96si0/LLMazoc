package com.mobilellm.data

import com.mobilellm.core.FileKind
import com.mobilellm.core.FileRef
import com.mobilellm.core.Memory
import com.mobilellm.core.MemoryBook
import com.mobilellm.core.Prompts

data class Folder(val id: Long, val name: String)

/** 役割を決めた相手。null の項目は、選んだときに今の設定を変えない。 */
data class Assistant(
    val id: Long, val name: String, val instructions: String,
    val model: String? = null, val web: Boolean? = null, val deep: Boolean? = null, val collection: Long? = null,
)

data class Collection(val id: Long, val name: String, val files: Int, val chars: Long)
data class CollectionFile(val id: Long, val ref: FileRef)
data class SavedPrompt(val id: Long, val command: String, val title: String, val text: String)

/** 会話をまたいで使うもの。フォルダー、アシスタント、資料集、定型文、記憶。 */
class Library(private val db: Db, private val now: () -> Long = System::currentTimeMillis) : MemoryBook {
    suspend fun folders(): List<Folder> = db.read { query("SELECT id, name FROM folder ORDER BY name, id") { Folder(it.getLong(0), it.getText(1)) } }
    suspend fun addFolder(name: String): Long = db.write { insert("INSERT INTO folder(name) VALUES (?)", name.trim().take(40)) }
    suspend fun renameFolder(id: Long, name: String) = db.write { run("UPDATE folder SET name=? WHERE id=?", name.trim().take(40), id) }
    /** 中の会話は消えず、フォルダーから出る。 */
    suspend fun deleteFolder(id: Long) = db.write { run("DELETE FROM folder WHERE id=?", id) }

    suspend fun assistants(): List<Assistant> = db.read {
        query("SELECT id, name, instructions, model, web, deep, collection_id FROM assistant ORDER BY name, id") {
            Assistant(it.getLong(0), it.getText(1), it.getText(2), if (it.isNull(3)) null else it.getText(3), it.long(4)?.let { v -> v == 1L }, it.long(5)?.let { v -> v == 1L }, it.long(6))
        }
    }

    suspend fun assistant(id: Long) = assistants().firstOrNull { it.id == id }

    /** [Assistant.id] が 0 なら新しく作る。 */
    suspend fun save(a: Assistant): Long = db.write {
        val values = arrayOf<Any?>(a.name.trim().ifEmpty { "無題" }.take(40), a.instructions.trim().take(MAX_INSTRUCTIONS), a.model, a.web, a.deep, a.collection)
        if (a.id == 0L) insert("INSERT INTO assistant(name, instructions, model, web, deep, collection_id) VALUES (?,?,?,?,?,?)", *values)
        else { run("UPDATE assistant SET name=?, instructions=?, model=?, web=?, deep=?, collection_id=? WHERE id=?", *values, a.id); a.id }
    }

    suspend fun deleteAssistant(id: Long) = db.write { run("DELETE FROM assistant WHERE id=?", id) }

    suspend fun collections(): List<Collection> = db.read {
        query("SELECT c.id, c.name, count(f.id), coalesce(sum(f.chars),0) FROM collection c LEFT JOIN collection_file f ON f.collection_id=c.id GROUP BY c.id ORDER BY c.name, c.id") {
            Collection(it.getLong(0), it.getText(1), it.getLong(2).toInt(), it.getLong(3))
        }
    }

    suspend fun addCollection(name: String): Long = db.write { insert("INSERT INTO collection(name) VALUES (?)", name.trim().ifEmpty { "無題" }.take(40)) }
    suspend fun renameCollection(id: Long, name: String) = db.write { run("UPDATE collection SET name=? WHERE id=?", name.trim().ifEmpty { "無題" }.take(40), id) }
    suspend fun deleteCollection(id: Long) = db.write { run("DELETE FROM collection WHERE id=?", id) }

    suspend fun files(collection: Long): List<CollectionFile> = db.read {
        query("SELECT id, name, path, chars FROM collection_file WHERE collection_id=? ORDER BY id", collection) {
            CollectionFile(it.getLong(0), FileRef(it.getText(1), FileKind.Text, it.getText(2), "", it.getLong(3).toInt()))
        }
    }

    /** 上限を超えるなら false を返し、何も足さない。 */
    suspend fun addFile(collection: Long, f: FileRef): Boolean = db.write {
        require(f.kind == FileKind.Text)
        val (count, chars) = query("SELECT count(*), coalesce(sum(chars),0) FROM collection_file WHERE collection_id=?", collection) { it.getLong(0) to it.getLong(1) }.single()
        if (count >= MAX_FILES || chars + f.chars > MAX_CHARS) return@write false
        run("INSERT INTO collection_file(collection_id, name, path, chars) VALUES (?,?,?,?)", collection, f.name, f.path, f.chars)
        true
    }

    suspend fun deleteFile(id: Long) = db.write { run("DELETE FROM collection_file WHERE id=?", id) }

    suspend fun prompts(): List<SavedPrompt> = db.read {
        query("SELECT id, command, title, text FROM prompt ORDER BY command") { SavedPrompt(it.getLong(0), it.getText(1), it.getText(2), it.getText(3)) }
    }

    /** 同じ呼び名がすでにあれば false を返し、何も変えない。 */
    suspend fun save(p: SavedPrompt): Boolean = db.write {
        val command = Prompts.command(p.command) ?: return@write false
        if (query("SELECT id FROM prompt WHERE command=? AND id<>?", command, p.id) { it.getLong(0) }.isNotEmpty()) return@write false
        val title = p.title.trim().ifEmpty { command }.take(60)
        if (p.id == 0L) run("INSERT INTO prompt(command, title, text) VALUES (?,?,?)", command, title, p.text) else run("UPDATE prompt SET command=?, title=?, text=? WHERE id=?", command, title, p.text, p.id)
        true
    }

    suspend fun deletePrompt(id: Long) = db.write { run("DELETE FROM prompt WHERE id=?", id) }

    override suspend fun memories(): List<Memory> = db.read {
        query("SELECT id, text, always FROM memory ORDER BY always DESC, updated_at DESC, id DESC") { Memory(it.getLong(0), it.getText(1), it.getLong(2) == 1L) }
    }

    override suspend fun remember(text: String, always: Boolean): Long = db.write {
        val clean = text.trim().take(Memory.MAX_CHARS)
        // 同じ文を2度覚えない
        query("SELECT id FROM memory WHERE text=?", clean) { it.getLong(0) }.firstOrNull()
            ?: insert("INSERT INTO memory(text, always, updated_at) VALUES (?,?,?)", clean, always, now())
    }

    suspend fun update(m: Memory) = db.write { run("UPDATE memory SET text=?, always=?, updated_at=? WHERE id=?", m.text.trim().take(Memory.MAX_CHARS), m.always, now(), m.id) }
    suspend fun forget(id: Long) = db.write { run("DELETE FROM memory WHERE id=?", id) }

    companion object {
        const val MAX_INSTRUCTIONS = 1000
        const val MAX_FILES = 50

        /** 質問のたびに全部を探すので、待たせない量に抑える。 */
        const val MAX_CHARS = 1_000_000L
    }
}

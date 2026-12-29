package com.mobilellm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

data class Note(val id: Long, val title: String, val text: String, val updatedAt: Long)

/** [total] は、[notes] に入れなかった分も含む件数。 */
data class NoteHits(val notes: List<Note>, val total: Int)

interface NoteStore {
    /** [words] のどれかを含むメモを、一致した語の数、更新日の順に返す。 */
    suspend fun search(words: List<String>, limit: Int): NoteHits
    suspend fun save(title: String, text: String): Long
    suspend fun all(): List<Note>
    suspend fun delete(id: Long)
}

/** メモの2つのツール。アプリの中だけの操作なので、承認は求めない。 */
class NoteTools(private val notes: NoteStore) {
    val search = object : Tool {
        override val spec = InitialTools.searchNotes
        override fun risk(args: ToolArgs) = Risk.Auto
        override fun preview(args: ToolArgs) = "メモを検索: ${args.text("query")}"
        override suspend fun execute(args: ToolArgs): ToolResult {
            val query = args.text("query")
            var words = split(query, SPACES)
            var hits = notes.search(words, LIMIT)
            // 「合宿の集合時刻」のような続け書きでは見つからないので、助詞でも区切って探し直す
            if (hits.total == 0) {
                words = split(query, PARTICLES).filter { it.length > 1 || Character.isIdeographic(it.codePointAt(0)) }
                if (words.isNotEmpty()) hits = notes.search(words, LIMIT)
            }
            val items = hits.notes.map { "${it.title.take(30)}: ${snippet(it.text, words, 90)}" }.toMutableList()
            var shown = items.size
            fun result(): JsonArray {
                val rest = hits.total - shown
                return JsonArray((items + if (rest > 0) listOf("ほか${rest}件") else emptyList()).map(::JsonPrimitive))
            }
            // 上限で途中を切ると読めなくなるので、件数のほうを減らす
            while (items.size > 1 && result().toString().length > MAX_CHARS) { items.removeAt(items.lastIndex); shown-- }
            return ToolResult.Ok(if (hits.total == 0) JsonPrimitive("該当するメモはありません。") else result())
        }
    }

    val save = object : Tool {
        override val spec = InitialTools.saveNote
        override fun risk(args: ToolArgs) = Risk.Auto
        override fun preview(args: ToolArgs) = "メモを保存: ${args.text("title")}"
        override suspend fun execute(args: ToolArgs): ToolResult {
            notes.save(args.text("title"), args.text("text"))
            return ToolResult.Ok(JsonPrimitive("「${args.text("title")}」を保存しました。"))
        }
    }

    private companion object {
        const val LIMIT = 5
        const val MAX_CHARS = 400
        val SPACES = Regex("[\\s\u3000、,]+")
        val PARTICLES = Regex("[\\s\u3000、。,・?？のはをがにでとも]+")

        fun split(s: String, by: Regex) = s.split(by).filter { it.isNotEmpty() }.distinct().take(8)

        /** 長い本文は、最初に一致した語の周りだけを見せる。 */
        fun snippet(text: String, words: List<String>, size: Int): String {
            val flat = text.replace(Regex("\\s+"), " ")
            if (flat.length <= size) return flat
            val at = words.map { flat.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull() ?: 0
            val from = (at - size / 3).coerceIn(0, flat.length - size)
            return (if (from > 0) "…" else "") + flat.substring(from, from + size) + if (from + size < flat.length) "…" else ""
        }
    }
}

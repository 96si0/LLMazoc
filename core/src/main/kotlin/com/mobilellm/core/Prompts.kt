package com.mobilellm.core

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 定型文。`/呼び名` で呼び出し、`{{…}}` のところに日付や入力した値を入れる。 */
object Prompts {
    /** 利用者に入力してもらう欄。 */
    data class Field(val name: String, val kind: Kind, val hint: String = "", val default: String = "", val required: Boolean = false, val options: List<String> = emptyList())
    enum class Kind { Text, Area, Number, Date, Select, Check }

    private val SLOT = Regex("\\{\\{\\s*([^{}|]+?)\\s*(?:\\|([^{}]*))?\\}\\}")
    private val SETTING = Regex(":([a-z]+)(?:=(\"(?:[^\"\\\\]|\\\\.)*\"|\\[[^\\]]*\\]|[^:\\s]+))?")

    /** 呼び名として使える形に直す。使える文字が残らなければ null。 */
    fun command(raw: String): String? = raw.trim().trimStart('/').lowercase().replace(Regex("[\\s\u3000/]+"), "-").take(30).ifEmpty { null }

    /** 入力が `/…` の途中なら、その後ろの部分。 */
    fun typing(input: String): String? = Regex("[/／](\\S*)").matchEntire(input)?.groupValues?.get(1)?.lowercase()

    /** [text] にある入力欄を、出てくる順に返す。同じ名前は1つにまとめる。 */
    fun fields(text: String): List<Field> = SLOT.findAll(text).filterNot { it.groupValues[1] in AUTOMATIC }.map(::field).distinctBy { it.name }.toList()

    private fun field(m: MatchResult): Field {
        val rest = m.groupValues[2].trim()
        val kind = when (rest.substringBefore(':').trim()) {
            "textarea" -> Kind.Area; "number", "range" -> Kind.Number; "date" -> Kind.Date; "select" -> Kind.Select; "checkbox" -> Kind.Check; else -> Kind.Text
        }
        val set = SETTING.findAll(rest).associate { it.groupValues[1] to it.groupValues[2] }
        fun value(k: String) = set[k].orEmpty().removeSurrounding("\"").replace("\\\"", "\"")
        val options = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(set["options"].orEmpty()).map { it.groupValues[1].replace("\\\"", "\"") }.toList()
        return Field(m.groupValues[1], if (kind == Kind.Select && options.isEmpty()) Kind.Text else kind, value("placeholder"), value("default"), "required" in set, options)
    }

    /** [values] は入力した値、[clipboard] は使うときだけ読む。知らない名前は空にする。 */
    fun fill(text: String, now: LocalDateTime, values: Map<String, String> = emptyMap(), clipboard: () -> String = { "" }): String = SLOT.replace(text) { m ->
        when (val name = m.groupValues[1]) {
            "CURRENT_DATE" -> now.format(DateTimeFormatter.ISO_LOCAL_DATE)
            "CURRENT_TIME" -> now.format(TIME)
            "CURRENT_DATETIME" -> "${now.format(DateTimeFormatter.ISO_LOCAL_DATE)} ${now.format(TIME)}"
            "CURRENT_WEEKDAY" -> now.format(DAY)
            "CLIPBOARD" -> clipboard()
            else -> values[name].orEmpty()
        }
    }.trim()

    fun usesClipboard(text: String) = SLOT.findAll(text).any { it.groupValues[1] == "CLIPBOARD" }

    private val AUTOMATIC = setOf("CURRENT_DATE", "CURRENT_TIME", "CURRENT_DATETIME", "CURRENT_WEEKDAY", "CLIPBOARD")
    private val TIME = DateTimeFormatter.ofPattern("HH:mm")
    private val DAY = DateTimeFormatter.ofPattern("EEEE", Locale.JAPANESE)
}

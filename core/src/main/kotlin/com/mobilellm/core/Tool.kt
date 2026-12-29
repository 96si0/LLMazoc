package com.mobilellm.core

import java.time.LocalDate
import java.time.LocalTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

interface Tool {
    val spec: ToolSpec

    /** 引数によって段階を変えられる。 */
    fun risk(args: ToolArgs): Risk

    /** 承認画面に出す文。検査済みの引数だけから作り、モデルの文は使わない。 */
    fun preview(args: ToolArgs): String

    /** 今の状況では実行すべきでない引数なら、モデルに返す理由。 */
    fun refuse(args: ToolArgs): String? = null

    /** 取り消しに応じること。スレッドを塞ぐ処理は runInterruptible などで包む。 */
    suspend fun execute(args: ToolArgs): ToolResult
}

enum class Risk { Auto, Confirm }

/** 書き込みは、途中で止まると結果が分からない。その場合の記録と案内を読み取りと分けるための区別。 */
enum class Effect { Read, Write }

/** どんなときにモデルへ見せるか。使わないツールを見せると、文脈を使ううえに選び間違いも増える。 */
enum class Only { Always, Web, LongFile, Memory }

data class ToolSpec(
    val name: String,
    val description: String,
    val effect: Effect,
    val params: List<Param>,
    /** 引数どうしの関係の検査。問題があれば、モデルに返す理由を返す。 */
    val only: Only = Only.Always,
    /** 結果が長いツール。上限に [Limits.longResultChars] を使う。 */
    val longResult: Boolean = false,
    val rule: (ToolArgs) -> String? = { null },
) {
    init {
        require(params.size <= MAX_PARAMS) { "$name: 引数は${MAX_PARAMS}つまで" }
        require(params.map { it.name }.toSet().size == params.size) { "$name: 引数名が重複" }
    }

    companion object { const val MAX_PARAMS = 4 }
}

data class Param(val name: String, val type: ParamType, val description: String, val required: Boolean = true)

sealed interface ParamType {
    data class Text(val maxLength: Int, val multiLine: Boolean = false) : ParamType
    data class Integer(val min: Long, val max: Long) : ParamType
    /** YYYY-MM-DD */
    data object Date : ParamType
    /** HH:MM（24時間制） */
    data object Time : ParamType
}

/** 検査済みの引数。[ToolGate] だけが作る。 */
class ToolArgs internal constructor(private val values: Map<String, Any>) {
    fun text(name: String) = values.getValue(name) as String
    fun int(name: String) = values.getValue(name) as Long
    fun date(name: String) = values.getValue(name) as LocalDate
    fun time(name: String) = values.getValue(name) as LocalTime
    fun has(name: String) = name in values

    /** 記録と、同じ呼び出しかどうかの比較に使う。キーは名前順。 */
    val json: JsonObject = buildJsonObject {
        for ((k, v) in values.toSortedMap()) put(k, if (v is Long) JsonPrimitive(v) else JsonPrimitive(v.toString()))
    }

    override fun equals(other: Any?) = other is ToolArgs && values == other.values
    override fun hashCode() = values.hashCode()
    override fun toString() = json.toString()
}

sealed interface ToolResult {
    /** [source] は、画面に出典として出す「題名、改行、URL」。モデルには渡さない。 */
    data class Ok(val data: JsonElement, val source: String? = null) : ToolResult
    data class Fail(val message: String) : ToolResult
}

/** モデルに返す形。本文がどんな文でも、JSON の値として包む。 */
fun ToolResult.toModelJson(maxChars: Int): String = when (this) {
    is ToolResult.Ok -> {
        val s = data.toString()
        val body = if (s.length <= maxChars) data else JsonPrimitive(s.cut(maxChars) + "…（以下省略）")
        buildJsonObject { put("ok", JsonPrimitive(true)); put("data", body) }
    }
    is ToolResult.Fail -> buildJsonObject {
        put("ok", JsonPrimitive(false)); put("error", JsonPrimitive(message.cut(maxChars)))
    }
}.toString()

/** サロゲートペアの途中で切らない。 */
private fun String.cut(n: Int) =
    if (length <= n) this else take(if (n > 0 && this[n - 1].isHighSurrogate()) n - 1 else n)

class ToolRegistry(tools: List<Tool>) {
    private val byName = tools.associateBy { it.spec.name }

    init { require(byName.size == tools.size) { "ツール名が重複しています" } }

    val names: List<String> = tools.map { it.spec.name }
    operator fun get(name: String): Tool? = byName[name]
}

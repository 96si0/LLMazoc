package com.mobilellm.core

import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

sealed interface Verdict {
    data class Run(val tool: Tool, val args: ToolArgs) : Verdict
    data class Ask(val tool: Tool, val args: ToolArgs, val preview: String) : Verdict

    /** [malformed] は、呼び出しの形そのものが崩れていて引数を見るところまで進めなかったこと。 */
    /** [blocked] は、引数は正しいが、設定か端末の権限のために使えないこと。 */
    data class Reject(val reasonForModel: String, val malformed: Boolean = false, val blocked: Boolean = false) : Verdict
}

/** 設定で無効にされているか、端末の権限がないツールについて、使えない理由を返す。使えるなら null。 */
fun interface ToolPolicy {
    fun blockedReason(toolName: String): String?

    /** 使えないツールを、使えるようにする機会を設ける。権限を求める画面など。結果は [blockedReason] で確かめ直す。 */
    suspend fun obtain(toolName: String) {}
}

/** モデルの呼び出しを、実行してよい形かどうか検査する。判断にモデルの説明文は使わない。 */
class ToolGate(private val tools: ToolRegistry, private val policy: ToolPolicy = ToolPolicy { null }) {

    fun check(call: RawToolCall): Verdict {
        val tool = tools[call.name]
            ?: return Verdict.Reject("そのツールはありません。使えるのは ${tools.names.joinToString()} です。", malformed = true)
        val raw = call.args
            ?: return Verdict.Reject("引数を JSON として読み取れませんでした。形を直してください。", malformed = true)
        val spec = tool.spec

        // JSON の null は、値を渡さなかったのと同じに扱う
        val given = raw.filterValues { it !is JsonNull }
        val known = spec.params.associateBy { it.name }
        (given.keys - known.keys).let {
            if (it.isNotEmpty()) return Verdict.Reject(
                "${spec.name} にない引数があります。使える引数は ${known.keys.joinToString()} です。")
        }
        spec.params.filter { it.required && it.name !in given }.let { missing ->
            if (missing.isNotEmpty()) return Verdict.Reject("引数 ${missing.joinToString { it.name }} が必要です。")
        }

        val values = LinkedHashMap<String, Any>()
        for ((name, value) in given) {
            when (val r = parse(known.getValue(name).type, value)) {
                is Parsed.Good -> values[name] = r.value
                is Parsed.Bad -> return Verdict.Reject("引数 $name は${r.reason}")
            }
        }
        val args = ToolArgs(values)
        (spec.rule(args) ?: tool.refuse(args))?.let { return Verdict.Reject(it) }

        blockedReason(spec.name)?.let { return Verdict.Reject(it, blocked = true) }
        return when (tool.risk(args)) {
            Risk.Auto -> Verdict.Run(tool, args)
            Risk.Confirm -> Verdict.Ask(tool, args, tool.preview(args))
        }
    }

    /** 承認を待つ間に設定が変わることがあるので、実行の直前にも確かめる。 */
    fun blockedReason(toolName: String): String? = policy.blockedReason(toolName)

    suspend fun obtain(toolName: String) = policy.obtain(toolName)

    /** 今すぐ使えるか。 */
    fun ready(toolName: String) = tools[toolName] != null && policy.blockedReason(toolName) == null

    val names get() = tools.names
    fun writes(toolName: String) = tools[toolName]?.spec?.effect == Effect.Write

    private sealed interface Parsed {
        data class Good(val value: Any) : Parsed
        data class Bad(val reason: String) : Parsed
    }

    private fun parse(type: ParamType, value: JsonElement): Parsed {
        val p = value as? JsonPrimitive ?: return Parsed.Bad("、リストやオブジェクトではなく1つの値にしてください。")
        return when (type) {
            is ParamType.Text -> text(type, p)
            is ParamType.Integer -> integer(type, p)
            ParamType.Date -> Parsed.Bad("、実在する日付を YYYY-MM-DD の形で渡してください。").unless(
                p.matching(DATE)?.let { runCatching { LocalDate.parse(it) }.getOrNull() })
            ParamType.Time -> Parsed.Bad("、時刻を HH:MM（24時間制）の形で渡してください。").unless(
                p.matching(TIME)?.let { runCatching { LocalTime.parse(it) }.getOrNull() })
        }
    }

    private fun Parsed.Bad.unless(value: Any?): Parsed = if (value == null) this else Parsed.Good(value)

    private fun JsonPrimitive.matching(re: Regex) = content.takeIf { isString && re.matches(it) }

    private fun text(type: ParamType.Text, p: JsonPrimitive): Parsed {
        if (!p.isString) return Parsed.Bad("、文字列で渡してください。")
        val s = p.content.trim()
        return when {
            s.isEmpty() -> Parsed.Bad("、空にできません。")
            s.length > type.maxLength -> Parsed.Bad("、${type.maxLength}字以内にしてください。")
            // 承認画面の文を偽装できる、改行や文字の向きを変える制御文字を通さない
            s.any { it.isHidden(type.multiLine) } -> Parsed.Bad(
                if (type.multiLine) "、制御文字を含めないでください。" else "、改行や制御文字を含めず1行で渡してください。")
            else -> Parsed.Good(s)
        }
    }

    private fun Char.isHidden(multiLine: Boolean): Boolean = when {
        this == '\n' || this == '\t' || this == '\r' -> !multiLine
        isISOControl() -> true
        else -> this in '\u202A'..'\u202E' || this in '\u2066'..'\u2069' ||
            this == '\u200E' || this == '\u200F' || this == '\u061C' || this == '\u2028' || this == '\u2029'
    }

    private fun integer(type: ParamType.Integer, p: JsonPrimitive): Parsed {
        val bad = Parsed.Bad("、${type.min}〜${type.max} の整数で渡してください。")
        // 10.0 のような表記は整数とみなす。桁の大きすぎる指数表記は展開しない
        if (p.isString || p.content.length > 30) return bad
        val n = p.content.toBigDecimalOrNull() ?: return bad
        if (n < BigDecimal(type.min) || n > BigDecimal(type.max)) return bad
        return bad.unless(runCatching { n.longValueExact() }.getOrNull())
    }

    private companion object {
        val DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
        val TIME = Regex("[0-9]{2}:[0-9]{2}")
    }
}

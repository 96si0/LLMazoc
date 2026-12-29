package com.mobilellm.engine

import com.mobilellm.core.RawToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * ツールの呼び出しを、始まりの記号を付けずに `search_notes{query:<|"|>合宿<|"|>}` と書いた返答を読み取る。
 * 圧縮した Gemma 4 E2B で実際に起きる。行の頭に、渡してあるツールの名前と `{` が続くときだけ呼び出しとみなす。
 * その後ろに書かれた「結果」はモデルの作り話なので、画面にも会話にも残さない。
 */
internal class LooseCalls(tools: List<String>) {
    private val starts = tools.flatMap { listOf("$it{", "call:$it{") }
    private val calls = tools.takeIf { it.isNotEmpty() }?.let { Regex("(?m)^[ \\t]*(?:call:)?(${it.joinToString("|", transform = Regex::escape)})\\{") }
    private val held = StringBuilder()
    private var found = false
    /** 持っている文が、行の頭から始まっているか。 */
    private var fresh = true

    /** 画面に出してよい分だけを返す。呼び出しの始まりかもしれない行は、分かるまで持っておく。 */
    fun take(text: String): String {
        if (calls == null) return text
        held.append(text)
        if (found) return ""
        val at = calls.findAll(held).firstOrNull { fresh || it.range.first > 0 }?.range?.first
        if (at != null) { found = true; return cut(at) }
        val line = held.lastIndexOf("\n") + 1
        val tail = held.substring(line).trimStart()
        return cut(if ((fresh || line > 0) && starts.any { it.startsWith(tail) }) line else held.length)
    }

    private fun cut(n: Int) = held.substring(0, n).also { held.delete(0, n); if (it.isNotEmpty()) fresh = it.endsWith("\n") }

    /** 持っていた残りの文と、読み取った呼び出し。 */
    fun finish(): Pair<String, List<RawToolCall>> {
        if (!found) return cut(held.length) to emptyList()
        return "" to calls!!.findAll(held).map { m -> RawToolCall(m.groupValues[1], arguments(held.substring(m.range.last))) }.toList()
    }

    companion object {
        private val PAIR = Regex("""\s*"?([A-Za-z_]\w*)"?\s*:\s*(?:<\|"\|>(.*?)<\|"\|>|"((?:[^"\\]|\\.)*)"|(-?\d+(?:\.\d+)?|true|false|null))\s*([,}])""", RegexOption.DOT_MATCHES_ALL)

        /** `{` から始まる文を読む。入れ子や、途中で切れたものは null にして、呼び出し方の誤りとして扱わせる。 */
        fun arguments(s: String): JsonObject? {
            if (s.drop(1).trimStart().startsWith("}")) return JsonObject(emptyMap())
            val out = LinkedHashMap<String, JsonElement>(); var at = 1
            while (true) {
                val m = PAIR.matchAt(s, at) ?: return null
                val (key, own, quoted, bare, end) = m.destructured
                out[key] = when {
                    bare.isNotEmpty() -> Json.parseToJsonElement(bare)
                    m.groups[3] != null -> runCatching { Json.parseToJsonElement("\"$quoted\"") }.getOrNull() ?: return null
                    else -> JsonPrimitive(own)
                }
                if (end == "}") return JsonObject(out)
                at = m.range.last + 1
            }
        }
    }
}

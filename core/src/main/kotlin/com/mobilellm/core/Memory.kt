package com.mobilellm.core

import kotlinx.serialization.json.JsonPrimitive

/** 会話をまたいで覚えておくこと。[always] なら毎回伝え、そうでなければ関係する発言のときだけ伝える。 */
data class Memory(val id: Long, val text: String, val always: Boolean) {
    companion object {
        const val MAX_CHARS = 200

        /** 毎回伝える分の合計。読ませるたびに時間がかかり、覚えておける会話も減る。 */
        const val ALWAYS_CHARS = 400
        const val RELATED_CHARS = 300

        /** 指示文に足す文。入りきらない分は、後のものから外す。 */
        fun always(all: List<Memory>): String = fit(all.filter { it.always }, ALWAYS_CHARS).let {
            if (it.isEmpty()) "" else "利用者について覚えていること:\n" + it.joinToString("\n") { m -> "・${m.text.oneLine()}" }
        }

        /** [question] に関係する記憶。なければ空。 */
        fun related(all: List<Memory>, question: String): String {
            val asked = grams(question)
            val scored = all.filter { !it.always }.map { m -> m to grams(m.text).filter { it in asked } }
                // 漢字やカタカナの組が1つ合うか、弱い組が2つ合えば、関係があるとみなす
                .filter { (_, hit) -> hit.size >= 2 || hit.any { g -> g.length >= 2 && g.none { c -> c in 'ぁ'..'ゖ' } } }
                .sortedByDescending { it.second.size }.map { it.first }
            return fit(scored.take(5), RELATED_CHARS).let {
                if (it.isEmpty()) "" else "前に覚えたことのうち、次の発言に関係しそうなもの:\n" + it.joinToString("\n") { m -> "・${m.text.oneLine()}" } + "\n（覚えていることはここまで）\n"
            }
        }

        private fun String.oneLine() = replace(Regex("\\s+"), " ")
        private fun fit(all: List<Memory>, room: Int): List<Memory> {
            var left = room
            return all.filter { m -> (m.text.length <= left).also { if (it) left -= m.text.length } }
        }
    }
}

interface MemoryBook {
    suspend fun memories(): List<Memory>
    suspend fun remember(text: String, always: Boolean): Long
}

/**
 * 記憶に加えるツール。必ず利用者の承認を求める。
 * 記憶は後の会話すべてに効くので、Web のページなどに仕込まれた文が、気づかないうちに残ると害が大きい。
 */
class MemoryTool(private val store: MemoryBook) : Tool {
    override val spec = SPEC
    override fun risk(args: ToolArgs) = Risk.Confirm
    override fun preview(args: ToolArgs) = "今後の会話でも使うため、次のことを覚えます。\n「${args.text("fact")}」"
    override suspend fun execute(args: ToolArgs): ToolResult {
        store.remember(args.text("fact"), always = false)
        return ToolResult.Ok(JsonPrimitive("覚えました。"))
    }

    companion object {
        val SPEC = ToolSpec(
            "remember", "利用者が「覚えておいて」と頼んだ、利用者自身の事実や好みを、今後の会話のために記憶する。予定やメモの保存には使わない", Effect.Write,
            listOf(Param("fact", ParamType.Text(Memory.MAX_CHARS), "覚える事実。後で読んでも分かる1文。例: 利用者は辛い物が苦手")),
            only = Only.Memory,
        )
    }
}

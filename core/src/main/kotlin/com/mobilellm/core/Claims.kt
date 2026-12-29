package com.mobilellm.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * ツールを呼ばずに、操作したように書いた返答を見分ける。
 * モデルは、頼まれた操作を文章だけで「追加しました」と済ませることがある。指示文では防ぎきれない。
 */
object Claims {
    private val TOPIC = Regex("予定|カレンダー|メモ|タイマー")
    private val DONE = Regex("(?:(?:追加|保存|登録|設定|開始|記録|メモ|セット|作成)(?:を)?(?:いた)?し|入れ|かけ|残し)(?:ておき)?(?:ました|ます)(?!か)")

    /** 調べていないのに、調べた結果のように書いたもの。 */
    private val READ = Regex("(?:確認|検索)(?:いた)?し(?:ます|ました)(?!か)|調べ(?:ます|ました)(?!か)|空いてい(?:ます|ません)|(?:予定|メモ)(?:は|が)(?:特に|何も)?(?:ありません|見つかりません|入っていません)")

    /** 済んだことを尋ねている発言。答えに「保存しました」とあっても、おかしくない。 */
    private val ASKING_PAST = Regex("(?:した|ました|してた|たっけ)(?:か|の|っけ)?[？?。]?\\s*$")

    /** 答えが日々変わるか、調べることを頼まれている発言。 */
    private val FRESH = Regex("(?:いま|今|現在)の|最新|最近の|今年の|今[日週月]の(?:天気|ニュース)|明日の天気|ニュース|株価|為替|相場|(?:ウェブ|(?i:web)|ネット|インターネット)(?:で|を|の)|調べて|検索して")

    /** Web を使えるのに、調べずに答えてはいけない発言か。モデルの知識は古く、本人はそれに気づかない。 */
    fun needsWeb(user: String) = FRESH.containsMatchIn(user) && !TOPIC.containsMatchIn(user)

    private val URL = Regex("https?://[!-~&&[^\\s\"'<>()\\[\\]{}|\\\\^`]]+")

    /** 利用者が書いた最初の URL。 */
    fun url(user: String): String? = URL.find(user)?.value?.trimEnd('.', ',')

    /** 小さいモデルは、URL を渡されても「読めません」と答えることが多い。 */
    fun nudgePage(user: String, url: String) = "あなたは read_page で Web のページを読めます。page に $url を、looking_for に知りたいことを渡して読んでから、次の依頼に答えてください。\n${user.take(500)}"

    fun nudgeWeb(user: String) = "その答えは古い知識かもしれません。web_search で調べてから、次の依頼に答えてください。\n${user.take(500)}"

    private val KEEP = Regex("(?:覚え|おぼえ|憶え)といて|(?:覚えて|おぼえて|憶えて|記憶して)(?:おいて|おいといて|といて|ください|下さい|ほしい|欲しい|くれ|ね|[。！!]|\\s*$)")
    private val KEPT = Regex("(?:覚えて|記憶して)おき(?:ます|ました)|(?:覚え|記憶し)(?:ます|ました)(?!か)")

    /** 今後のために覚えるよう頼んでいる発言か。「覚えてる？」のような質問は当たらない。 */
    fun asksToRemember(user: String) = KEEP.containsMatchIn(user) && !TOPIC.containsMatchIn(user)

    /** 覚えると答えたもの。ツールを呼ばずに言うと、次の会話では忘れている。 */
    fun saysRemembered(reply: String) = KEPT.containsMatchIn(reply)

    fun nudgeRemember(user: String) = "まだ記憶されていません。remember の fact に、覚えることを1文で渡してください。\n${user.take(500)}"

    /** 長い文章の中の言い回しまで拾わないための上限。 */
    private const val SHORT = 200

    private val FINISHED = Regex("(?:(?:追加|保存|登録|設定|開始|記録|メモ|セット|作成)(?:を)?(?:いた)?し|入れ|かけ|残し)(?:ておき)?ました(?!か)")

    /** 書き込みを試みたが、拒否や失敗で1つも済んでいないときに、済んだと書いたもの。 */
    fun falselyFinished(user: String, reply: String) =
        reply.length <= SHORT && !ASKING_PAST.containsMatchIn(user) && FINISHED.containsMatchIn(reply)

    /** [wrote] は書き込みのツールを、[called] は何かのツールを、この依頼で1度でも呼んだこと。 */
    fun unbacked(user: String, reply: String, toolNames: Collection<String>, wrote: Boolean, called: Boolean): Boolean {
        // 呼び出しの形を、文章として書いてしまったもの
        if (toolNames.any { Regex("\\b${Regex.escape(it)}\\s*[({]").containsMatchIn(reply) }) return true
        if (reply.length > SHORT || (!TOPIC.containsMatchIn(user) && !TOPIC.containsMatchIn(reply))) return false
        return !wrote && !ASKING_PAST.containsMatchIn(user) && DONE.containsMatchIn(reply) || !called && READ.containsMatchIn(reply)
    }

    /**
     * 返答の全体が、モデル本来の書き方 `name{key:<|"|>値<|"|>}` の呼び出しなら、それを取り出す。
     * 始まりの目印を付け忘れると、文章として届く。取り出した後の検査と承認は、普通の呼び出しと同じ。
     */
    fun salvage(reply: String, toolNames: Collection<String>): RawToolCall? {
        val m = CALL.matchEntire(reply.trim()) ?: return null
        if (m.groupValues[1] !in toolNames) return null
        val args = LinkedHashMap<String, JsonElement>()
        var rest = m.groupValues[2]
        while (rest.isNotEmpty()) {
            val a = ARG.matchAt(rest, 0) ?: return null
            val (key, text, number) = a.destructured
            if (args.put(key, if (number.isEmpty()) JsonPrimitive(text) else JsonPrimitive(number.toLong())) != null) return null
            rest = rest.substring(a.range.last + 1)
        }
        return RawToolCall(m.groupValues[1], JsonObject(args))
    }

    private const val QUOTE = "<\\|\"\\|>"
    private val CALL = Regex("(?:call:)?(\\w+)\\{(.*)\\}", RegexOption.DOT_MATCHES_ALL)
    private val ARG = Regex("(\\w+):(?:$QUOTE(.*?)$QUOTE|(-?\\d{1,9}))(?:,|$)", RegexOption.DOT_MATCHES_ALL)

    /** 済んでいない操作を済んだと書いたときに、言い直させる文。 */
    const val CORRECTION = "その操作は実行されていません。予定もメモもタイマーも、何も変わっていません。実行していないことを、一言で伝えてください。"

    /** 依頼をもう一度そのまま入れる。「呼び出していない」とだけ伝えると、謝るだけで終わりやすい。 */
    fun nudge(user: String) = "まだ実行されていません。次の依頼を、ツールを使って実行してください。\n${user.take(500)}"
}

package com.mobilellm.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import com.mobilellm.web.Provider
import com.mobilellm.web.WebException
import kotlinx.coroutines.launch

/** 検索サービスの API キーを入れる画面。 */
class ApiKeysActivity : RowsActivity() {
    override val heading = "API キー"

    /** 確かめた結果。画面を閉じるまで残す。 */
    private val results = HashMap<Provider, Pair<String, Tone>>()

    override suspend fun rows(): List<View> = buildList {
        add(text("自分で取得した、検索サービスの API キーなどを入れます。キーは暗号化してこの端末の中だけに保存し、そのサービス以外には送りません。料金は、キーの持ち主にかかります。").apply { setPadding(0, 0, 0, dp(12)) })
        for (p in Provider.entries.filter { it.key != Provider.Key.None }) {
            val now = app.settings.searchKey(p)
            val address = p.key == Provider.Key.Address
            val used = p in SearchPlan.of(app.settings.search)
            val state = when {
                now == null -> if (p.key == Provider.Key.Optional) "未設定（なくても、回数の制限つきで使えます）" else "未設定"
                address -> now
                else -> "設定済み（${mask(now)}）"
            }
            fun act(name: String, icon: Int, run: () -> Unit) = button(name, icon = icon, small = true) { run() }.apply { contentDescription = "${p.label} の$name" }
            val acts = if (now == null) listOf(act("設定", R.drawable.ic_key) { edit(p, address) }, act("取得先", R.drawable.ic_open_in) { visit(p) }) else listOf(
                act("変更", R.drawable.ic_edit) { edit(p, address) }, act("確かめる", R.drawable.ic_checkmark) { test(p) },
                act("削除", R.drawable.ic_delete) { confirm("${p.label} の設定を削除しますか", "この端末から消します。サービス側のキーは無効になりません。", "削除") { app.settings.setSearchKey(p, null); results -= p; reload() } })
            add(card(*listOfNotNull(text(p.label, Type.Title), text(state + if (used) "・検索に使用中" else "", Type.Detail),
                results[p]?.let { (said, tone) -> Alert(this@ApiKeysActivity, tone).apply { say(said); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) } } }, flow(*acts.toTypedArray())).toTypedArray()))
        }
        val token = app.settings.hubToken
        add(section("モデルの配布元"))
        add(card(text("Hugging Face のアクセストークン", Type.Title), text(if (token == null) "未設定（同意の要らないモデルだけなら、なくても取得できます）" else "設定済み（${mask(token)}）", Type.Detail),
            text("配布元での同意が要るモデルを取得するときに使います。Hugging Face にだけ送ります。読み取りだけの権限（Read）で作ってください。", Type.Detail),
            flow(button(if (token == null) "設定" else "変更", icon = R.drawable.ic_key, small = true) { editToken() }.apply { contentDescription = "Hugging Face のトークンを設定" },
                if (token == null) button("取得先", icon = R.drawable.ic_open_in, small = true) { open("https://huggingface.co/settings/tokens") }.apply { contentDescription = "Hugging Face のトークンの取得先" }
                else button("削除", icon = R.drawable.ic_delete, small = true) { confirm("トークンを削除しますか", "この端末から消します。Hugging Face 側のトークンは無効になりません。", "削除") { app.settings.setHubToken(null); reload() } }.apply { contentDescription = "Hugging Face のトークンを削除" })))
        add(text("「確かめる」は、「富士山」という語で1回だけ検索します。その分の利用回数がかかります。", Type.Detail))
    }

    private fun mask(key: String) = if (key.length >= 12) "…" + key.takeLast(4) else "…"

    private fun edit(p: Provider, address: Boolean) = form(p.label, listOf(TextEntry(if (address) "サーバーの URL" else "API キー", if (address) app.settings.searchKey(p).orEmpty() else "", if (address) "https://…" else "ここに貼り付け", 500, required = true, secret = !address)),
        about = if (address) "https で公開したサーバーに限ります。JSON での応答を許す設定が要ります。" else "${p.site} で取得したキーを貼り付けてください。") { (v) ->
        val key = v.trim()
        when {
            address && !key.startsWith("https://") -> "https:// で始まる URL を入れてください。"
            key.any { it !in '!'..'~' } -> "空白や全角の文字が混ざっています。もう一度、貼り付けてください。"
            !app.settings.setSearchKey(p, key) -> "保存できませんでした。もう一度試してください。"
            else -> { results -= p; reload(); offer(p); null }
        }
    }

    /** 入れただけでは使われないサービスなら、使うかを尋ねる。 */
    private fun offer(p: Provider) {
        if (p in SearchPlan.of(app.settings.search)) return
        confirm("${p.label} を検索に使いますか", "検索する語の送り先が ${p.label} に変わります。「設定」の「Web の検索」で、いつでも戻せます。", "使う") { changeSearch(p); reload() }
    }

    private fun test(p: Provider) {
        results[p] = "確かめています…" to Tone.Informative; reload()
        app.scope.launch {
            results[p] = try {
                if (app.searchers.getValue(p).find("富士山").isEmpty()) "つながりましたが、結果が0件でした。" to Tone.Notice else "使えます。" to Tone.Positive
            } catch (e: WebException) { "使えませんでした。${e.message.orEmpty()}" to Tone.Negative } catch (e: java.io.IOException) { "通信できませんでした。" to Tone.Negative }
            reload()
        }
    }

    private fun editToken() = form("Hugging Face のアクセストークン", listOf(TextEntry("アクセストークン", hint = "hf_…", max = 200, required = true, secret = true))) { (v) ->
        val t = v.trim()
        if (!t.matches(Regex("hf_[A-Za-z0-9]{10,}"))) "hf_ で始まるトークンを貼り付けてください。" else if (!app.settings.setHubToken(t)) "保存できませんでした。もう一度試してください。" else { reload(); null }
    }

    private fun visit(p: Provider) = open("https://${p.site}")
    private fun open(url: String) = try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: ActivityNotFoundException) { toast("ブラウザーを開けませんでした。") }
}

/** 検索サービスを変える。送り先が変わるので、「Web」を切り、入れるときにもう一度説明する。 */
internal fun android.app.Activity.changeSearch(p: Provider?) {
    val settings = (application as HarnessApp).settings
    if (settings.search == p) return
    settings.search = p
    if (settings.tuning.web) {
        settings.tuning = settings.tuning.copy(web = false)
        toast("送り先が変わったので、「Web」を切りました。会話の画面で入れ直してください。")
    }
}

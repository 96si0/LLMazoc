package com.mobilellm.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** このアプリと、使っている部品のライセンス。一覧は assets/licenses/components.tsv にある。 */
class LicensesActivity : RowsActivity() {
    override val heading = "ライセンス"

    override suspend fun rows(): List<View> = buildList {
        add(section("このアプリ"))
        add(entry(getString(R.string.app_name), "Apache License 2.0", "Copyright 2026 ku6si0", null, "apache-2.0.txt"))
        val parts = assets.open("licenses/components.tsv").bufferedReader().use { it.readLines() }.filter { it.isNotBlank() }.map { it.split('\t') }
        for ((group, rows) in parts.groupBy { it[0] }) {
            add(section(group))
            rows.forEach { add(entry(it[1], it[2], it[3], it[4], it[5])) }
        }
        add(section("言語モデル", "モデルのファイルは、このアプリには入っていません。取得したモデルには、それぞれのライセンスが当てはまります。"))
        for (e in app.registry.entries.value) add(card(*listOfNotNull(text(e.title, Type.Title), text(if (e.repo.isEmpty()) "端末のファイルから取り込んだもの。もとの配布元で確かめてください。" else "${e.license.ifEmpty { "ライセンスの記載なし" }}\n配布元: ${e.repo}", Type.Detail),
            if (e.repo.isEmpty()) null else flow(button("配布元", icon = R.drawable.ic_open_in, small = true) { browse(e.page) }.apply { contentDescription = "${e.title} の配布元" })).toTypedArray()))
        add(section("商標など"))
        add(text("Adobe、Spectrum、Source は Adobe の、Gemma、LiteRT、Android は Google LLC の、Hugging Face は Hugging Face, Inc. の商標または登録商標です。このアプリは、これらの会社や、機能の参考にした Open WebUI が作ったものでも、認めたものでもありません。", Type.Small))
    }

    private fun entry(name: String, license: String, about: String, url: String?, file: String) = card(text(name, Type.Title), text("$license\n$about", Type.Detail), flow(*listOfNotNull(
        button("全文", icon = R.drawable.ic_file_text, small = true) { startActivity(Intent(this, LicenseTextActivity::class.java).putExtra("file", file).putExtra("name", name)) }.apply { contentDescription = "$name のライセンスの全文" },
        url?.let { u -> button("配布元", icon = R.drawable.ic_open_in, small = true) { browse(u) }.apply { contentDescription = "$name の配布元" } }).toTypedArray()))

    private fun browse(url: String) = try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: ActivityNotFoundException) { toast("ブラウザーを開けませんでした。") }
}

/** 長い文を、見えている分だけ組んで出す。第三者の表記は数万行ある。 */
class LicenseTextActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val file = intent.getStringExtra("file").orEmpty().substringAfterLast('/')
        val pieces = assets.open("licenses/$file").bufferedReader().useLines { all -> all.chunked(LINES).map { it.joinToString("\n") }.toList() }
        setPaddedContent(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(8), dp(12), dp(8))
                addView(iconButton(R.drawable.ic_chevron_left, "戻る") { finish() })
                addView(text(intent.getStringExtra("name").orEmpty(), Type.Heading), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
            })
            addView(ListView(context).apply {
                divider = null; isFastScrollEnabled = true; selector = android.graphics.drawable.ColorDrawable(0)
                adapter = object : BaseAdapter() {
                    override fun getCount() = pieces.size
                    override fun getItem(at: Int) = pieces[at]
                    override fun getItemId(at: Int) = at.toLong()
                    override fun getView(at: Int, old: View?, parent: ViewGroup) = ((old as? TextView) ?: text("", Type.Detail).apply { setPadding(dp(16), 0, dp(24), 0) }).apply { text = pieces[at] }
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    private companion object { const val LINES = 30 }
}

package com.mobilellm.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import com.mobilellm.core.InitialTools
import com.mobilellm.core.Note
import com.mobilellm.data.ConversationInfo
import com.mobilellm.web.Provider
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 上に題と戻るボタンを置き、下に縦に並べるだけの画面。開くたびに中身を作り直す。 */
abstract class RowsActivity : Activity() {
    protected val app get() = application as HarnessApp
    protected var ui: CoroutineScope? = null
    private lateinit var list: LinearLayout

    /** 画面の題。 */
    protected abstract val heading: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        list = column().apply { setPadding(dp(16), dp(4), dp(16), dp(24)) }
        setPaddedContent(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(8), dp(12), dp(8))
                addView(iconButton(R.drawable.ic_chevron_left, "戻る") { finish() })
                addView(text(heading, Type.Heading), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
                corner()?.let(::addView)
            })
            top()?.let(::addView)
            addView(ScrollView(context).apply { addView(list) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    /** 題の右に置く、この画面の主な操作。 */
    protected open fun corner(): View? = null

    /** 作り直さずに、上に置いておくもの。検索欄など。 */
    protected open fun top(): View? = null

    override fun onStart() {
        super.onStart()
        ui = CoroutineScope(Dispatchers.Main.immediate + Job())
        reload()
    }

    override fun onStop() {
        ui?.cancel()
        super.onStop()
    }

    protected fun reload() { ui?.launch { val rows = rows(); list.removeAllViews(); rows.forEach(list::addView) } }
    protected abstract suspend fun rows(): List<View>

    /** 中の区切り。 */
    protected fun section(name: String, about: String? = null) = column(*listOfNotNull(text(name, Type.Section), about?.let { text(it, Type.Detail) }).toTypedArray()).apply { setPadding(0, dp(18), 0, dp(8)) }

    /** 何もないときに出す。 */
    protected fun empty(icon: Int, name: String, about: String) = column(picture(icon, 40, R.color.subdued), text(name, Type.Section).apply { gravity = Gravity.CENTER }, text(about, Type.Small).apply { gravity = Gravity.CENTER }, gap = 6).apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(56), dp(24), dp(24)) }

    protected fun confirm(title: String, message: String, yes: String, action: () -> Unit) {
        dialog(title, message, yes = yes, kind = if (yes in listOf("削除", "消す")) Kind.Negative else Kind.Accent) { action(); true }
    }

    protected fun day(millis: Long): String = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(DAY)

    private companion object { val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm") }
}

class ConversationsActivity : RowsActivity() {
    private var words = ""
    private var folder: Long? = null
    private lateinit var shelf: android.widget.Button

    override val heading = "会話"
    override fun corner() = iconButton(R.drawable.ic_more, "会話のまとめての操作") { tray(heading, listOf(Item("ファイルから取り込む", R.drawable.ic_import) { import() }, Item("すべて書き出す（JSON）", R.drawable.ic_export) { export(null) })) }

    override fun top() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(8))
        addView(field(hint = "題名と本文を探す", name = "会話を探す").apply {
            isSingleLine = true; setCompoundDrawablesRelative(icon(R.drawable.ic_search), null, null, null); compoundDrawablePadding = dp(10)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable) { words = s.toString(); reload() }
                override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
            })
        })
        shelf = button("すべての会話", icon = R.drawable.ic_folder, small = true) { folders() }
        addView(flow(shelf))
    }

    override suspend fun rows(): List<View> {
        val names = app.library.folders().associate { it.id to it.name }
        if (folder !in names) folder = null
        val all = app.store.conversations(words).filter { folder == null || it.folder == folder }
        shelf.text = folder?.let { names[it] } ?: "すべての会話"
        val about = (if (words.isNotBlank()) (if (all.isEmpty()) "見つかりませんでした。" else "${all.size}件見つかりました。") else if (all.isEmpty()) "" else if (folder == null) "この端末の中だけに保存しています。" else "")
        if (all.isEmpty() && words.isBlank()) return listOf(empty(R.drawable.ic_chat, "まだ会話はありません", "会話を始めると、ここに並びます。"))
        return listOf(text(about, Type.Detail).apply { setPadding(0, 0, 0, dp(8)); visibility = if (about.isEmpty()) View.GONE else View.VISIBLE }) + all.map { c ->
            link(if (c.pinned) R.drawable.ic_pin_on else R.drawable.ic_chat, c.title, day(c.updatedAt) + (c.folder?.let { "・${names[it]}" } ?: "")) { if (idle()) { app.chat.open(c.id); finish() } }.apply {
                contentDescription = (if (c.pinned) "固定した会話、" else "") + "${c.title}、${day(c.updatedAt)}"
                // 行の右端は、進む印の代わりに、その会話の操作を置く
                removeViewAt(childCount - 1); addView(iconButton(R.drawable.ic_more, "「${c.title}」の操作") { more(c, names) }); setPadding(paddingLeft, dp(8), dp(6), dp(8))
            }
        }
    }

    private fun more(c: ConversationInfo, names: Map<Long, String>) {
        val actions = listOf<Pair<String, () -> Unit>>(
            (if (c.pinned) "固定をやめる" else "上に固定する") to { then { app.store.pin(c.id, !c.pinned) } },
            "題名を変える" to { form("題名を変える", listOf(TextEntry("題名", c.title, max = 80, required = true))) { (t) -> then { app.store.rename(c.id, t) }; null } },
            "フォルダーに入れる" to {
                val ids = names.keys.toList()
                pick("フォルダー", listOf("どこにも入れない") + ids.map { names.getValue(it) } + "新しいフォルダー…") { i ->
                    if (i <= ids.size) then { app.store.move(c.id, if (i == 0) null else ids[i - 1]) }
                    else form("新しいフォルダー", listOf(TextEntry("名前", max = 40, required = true)), "作る") { (n) -> then { app.store.move(c.id, app.library.addFolder(n)) }; null }
                }
            },
            "文章で共有する" to { share(c) }, "書き出す（JSON）" to { export(c.id) },
            "削除する" to {
                confirm("この会話を削除しますか", "「${c.title}」\n元に戻せません。保存したメモや予定は消えません。", "削除") {
                    if (idle()) ui?.launch { app.chat.delete(c.id)?.join(); reload() }
                }
            })
        pick(c.title, actions.map { it.first }, icons = listOf(if (c.pinned) R.drawable.ic_pin_off else R.drawable.ic_pin_on, R.drawable.ic_edit, R.drawable.ic_folder_move_to, R.drawable.ic_share_android, R.drawable.ic_export, R.drawable.ic_delete)) { actions[it].second() }
    }

    private fun then(work: suspend () -> Unit) { ui?.launch { work(); reload() } }

    private fun folders() { ui?.launch {
        val all = app.library.folders()
        pick("フォルダー", listOf("すべての会話") + all.map { it.name } + (if (folder == null) emptyList() else listOf("このフォルダーの名前を変える", "このフォルダーを消す")), at = all.indexOfFirst { it.id == folder } + 1,
            icons = List(all.size + 1) { R.drawable.ic_folder } + listOf(R.drawable.ic_edit, R.drawable.ic_delete)) { i ->
            when {
                i == 0 -> { folder = null; reload() }
                i <= all.size -> { folder = all[i - 1].id; reload() }
                i == all.size + 1 -> form("名前を変える", listOf(TextEntry("名前", all.first { it.id == folder }.name, max = 40, required = true))) { (n) -> then { app.library.renameFolder(folder!!, n) }; null }
                else -> confirm("このフォルダーを消しますか", "中の会話は消えず、フォルダーから出ます。", "消す") { val f = folder!!; folder = null; then { app.library.deleteFolder(f) } }
            }
        }
    } }

    private fun share(c: ConversationInfo) { ui?.launch {
        val text = app.store.shown(c.id).joinToString("\n\n") { "自分: ${it.user}\n\n返答: ${it.end?.text.orEmpty()}" }
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, c.title).putExtra(Intent.EXTRA_TEXT, text.take(100_000)), "共有する"))
    } }

    private var exporting: Long? = null
    @Suppress("DEPRECATION")
    private fun export(id: Long?) {
        exporting = id
        val name = "conversations-${java.time.LocalDate.now()}.json"
        runCatching { startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json").putExtra(Intent.EXTRA_TITLE, name), EXPORT) }
    }

    @Suppress("DEPRECATION")
    private fun import() { runCatching { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/*", "application/octet-stream")), IMPORT) } }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putLong("exporting", exporting ?: -1) }
    override fun onRestoreInstanceState(saved: Bundle) { super.onRestoreInstanceState(saved); exporting = saved.getLong("exporting", -1).takeIf { it >= 0 } }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        app.scope.launch {
            val said = try {
                if (requestCode == EXPORT) {
                    val json = app.chatFiles.export(exporting)
                    withContext(Dispatchers.IO) { (contentResolver.openOutputStream(uri, "wt") ?: error("開けない")).use { it.write(json.toByteArray()) } }
                    "書き出しました。暗号化していないので、置き場所に気をつけてください。"
                } else {
                    val text = withContext(Dispatchers.IO) { (contentResolver.openInputStream(uri) ?: error("開けない")).use { i -> i.readNBytes(MAX_IMPORT + 1) } }
                    require(text.size <= MAX_IMPORT) { "ファイルが大きすぎます。" }
                    app.chatFiles.import(text.decodeToString()).let { "${it.added}件を取り込みました。" + if (it.skipped > 0) "${it.skipped}件は読めませんでした。" else "" }
                }
            } catch (e: IllegalArgumentException) { e.message ?: "読めないファイルです。" } catch (e: java.io.IOException) { "ファイルを読み書きできませんでした。" } catch (e: IllegalStateException) { "ファイルを開けませんでした。" }
            toast(said); reload()
        }
    }

    private fun idle() = (app.chat.state.value.busySince == null).also { if (!it) toast("返答の途中です。終わってから操作してください。") }
    private companion object { const val EXPORT = 1; const val IMPORT = 2; const val MAX_IMPORT = 30_000_000 }
}

class NotesActivity : RowsActivity() {
    override val heading = "メモ"
    override fun corner() = button("書く", Kind.Accent, R.drawable.ic_edit) { edit(null) }

    override suspend fun rows(): List<View> {
        val all = app.notes.all()
        if (all.isEmpty()) return listOf(empty(R.drawable.ic_sticky_note, "まだメモはありません", "会話で「メモして」と頼むか、\n「書く」を押すと書けます。"))
        return listOf(text("会話を削除しても、メモは残ります。", Type.Detail).apply { setPadding(0, 0, 0, dp(8)) }) + all.map { n ->
            card(text(n.title, Type.Title), text(n.text).apply { setTextColor(getColor(R.color.neutral)); setTextIsSelectable(true) }, text(day(n.updatedAt), Type.Detail), flow(
                button("直す", icon = R.drawable.ic_edit, small = true) { edit(n) },
                button("削除", icon = R.drawable.ic_delete, small = true) {
                    confirm("このメモを削除しますか", "「${n.title}」\n元に戻せません。", "削除") { ui?.launch { app.notes.delete(n.id); reload() } }
                }))
        }
    }

    private fun edit(n: Note?) = form(if (n == null) "メモを書く" else "メモを直す", listOf(TextEntry("題名", n?.title.orEmpty(), max = 100, required = true), TextEntry("本文", n?.text.orEmpty(), max = 10_000, lines = 5, required = true))) { (t, x) ->
        app.scope.launch { if (n == null) app.notes.save(t.trim(), x.trim()) else app.notes.update(n.id, t.trim(), x.trim()); reload() }
        null
    }
}

class SettingsActivity : RowsActivity() {
    override val heading = "設定"

    override suspend fun rows(): List<View> {
        val tools = listOf(
            InitialTools.searchNotes to "メモの検索", InitialTools.saveNote to "メモの保存",
            InitialTools.setTimer to "タイマーの開始（毎回確認します）",
            InitialTools.listEvents to "予定の参照", InitialTools.addEvent to "予定の追加（毎回確認します）",
        ).map { (spec, name) -> switch(name, app.settings.enabled(spec.name)) { app.settings.setEnabled(spec.name, it) } }
        return listOf(
            link(R.drawable.ic_properties, "返答の作り方", "temperature や top_p など、回答生成のパラメータを変えられます。") { go(TuningActivity::class.java) },
            link(R.drawable.ic_data, "モデル", "言語モデルを取得したり、手元のファイルから加えたりします。") { go(ModelsActivity::class.java) },
            link(R.drawable.ic_key, "API キー", "自分で取得した、検索サービスなどのキーを入れます。") { go(ApiKeysActivity::class.java) },
            link(R.drawable.ic_clock, "バックグラウンドの動作", "画面を離れた後の動きと、通知からの操作を決めます。") { go(BackgroundActivity::class.java) },
            section("使ってよい操作"), card(*tools.toTypedArray()),
            section("予定を追加するカレンダー"), card(calendars()),
            section("Web の検索", "会話の画面の「Web」を入れると、検索する語を、ここで選んだサービスへ送ります。使えないときは、Wikipedia だけを探します。料金と回数の制限は、各サイトで確かめてください。"), card(search()),
            section("画面の明るさ"), card(radios(listOf("端末の設定に合わせる", "明るい", "暗い"), app.settings.night) {
                app.settings.night = it; getSystemService(android.app.UiModeManager::class.java).setApplicationNightMode(it)
            }),
            section("このアプリについて"), link(R.drawable.ic_info_circle, "ライセンス", "このアプリと、使っている部品、素材、モデルのライセンスです。") { go(LicensesActivity::class.java) })
    }

    private fun search(): View {
        val all = listOf(null) + Provider.entries
        return radios(all.map { p ->
            if (p == null) "おまかせ（キー不要。Exa、だめなら Parallel）" else p.label + if (app.settings.searchKey(p) != null) "：設定済み" else when (p.key) { Provider.Key.Required -> "：キーが必要"; Provider.Key.Optional -> "：キーがなくても可"; Provider.Key.Address -> "：URL が必要"; else -> "" }
        }, all.indexOf(app.settings.search)) { changeSearch(all[it]); reload() }
    }

    private fun calendars(): View {
        if (app.calendar.blockedReason(InitialTools.listEvents.name) != null)
            return text("カレンダーの利用は、まだ許可されていません。会話で予定を頼んだときに確認します。")
        val all = app.calendar.writable()
        if (all.isEmpty()) return text("書き込めるカレンダーがありません。")
        return radios(all.map { "${it.name}（${it.account}）" }, all.indexOfFirst { it.id == app.calendar.target()?.id }) { app.settings.calendar = all[it].id }
    }
}

internal fun Activity.go(to: Class<out Activity>) = startActivity(Intent(this, to))

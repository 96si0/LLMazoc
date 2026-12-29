package com.mobilellm.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.view.View
import android.widget.LinearLayout
import com.mobilellm.core.FileKind
import com.mobilellm.core.Memory
import com.mobilellm.data.Assistant
import com.mobilellm.data.Collection
import com.mobilellm.data.Library
import com.mobilellm.data.SavedPrompt
import kotlinx.coroutines.launch

/** 会話をまたいで使うもの。アシスタント、資料集、定型文、記憶。 */
class LibraryActivity : RowsActivity() {
    override val heading = "ライブラリ"
    private var adding: Long? = null
    private var working: String? = null
    private val lib get() = app.library

    override suspend fun rows(): List<View> = buildList {
        add(text("ここに入れたものは、この端末の中だけに保存します。", Type.Detail))
        working?.let { add(Alert(this@LibraryActivity, if (it.endsWith("…")) Tone.Informative else Tone.Negative).apply { say(it) }) }

        val shelves = lib.collections()
        add(head("アシスタント", R.drawable.ic_user_avatar, "役割や口調を決めた相手です。新しい会話の始めに選びます。") { assistant(null, shelves) })
        for (a in lib.assistants()) add(item(a.name, listOfNotNull(a.instructions.take(80).ifEmpty { null }, a.model?.let { id -> model(id) }, a.collection?.let { c -> shelves.firstOrNull { it.id == c }?.let { "資料「${it.name}」" } },
            a.web?.let { if (it) "Web あり" else "Web なし" }, a.deep?.let { if (it) "じっくり" else null }).joinToString("・"),
            "直す" to { assistant(a, shelves) }, "削除" to { sure(a.name, "この相手を使った会話は残ります。") { lib.deleteAssistant(a.id); app.chat.state.value.let { s -> if (s.assistant?.id == a.id) app.chat.assign(null, s.collection) } } }))

        add(head("資料集", R.drawable.ic_folder, "何度も使う文書をまとめておくと、質問に関係する箇所を探して答えに使います。1つにつき${Library.MAX_FILES}件、合わせて${Library.MAX_CHARS / 10_000}万字まで。") {
            form("資料集を作る", listOf(TextEntry("名前", required = true, max = 40)), "作る") { (n) -> after { lib.addCollection(n) }; null }
        })
        for (c in shelves) {
            add(item(c.name, "${c.files}件・約${c.chars}字", "文書を足す" to { adding = c.id; choose() }, "名前" to { form("名前を変える", listOf(TextEntry("名前", c.name, required = true, max = 40))) { (n) -> after { lib.renameCollection(c.id, n) }; null } },
                "削除" to { sure(c.name, "中の文書の写しも消えます。元のファイルは消えません。") { lib.deleteCollection(c.id); app.chat.state.value.let { s -> if (s.collection?.id == c.id) app.chat.assign(s.assistant, null) }; app.attachments.sweep { app.store.filePaths() + app.chat.state.value.attached.map { it.path } } } }))
            for (f in lib.files(c.id)) add(item(f.ref.name, "「${c.name}」の文書・約${f.ref.chars}字", "外す" to { sure(f.ref.name, "資料集から外します。元のファイルは消えません。") { lib.deleteFile(f.id) } }, small = true))
        }

        add(head("定型文", R.drawable.ic_prompt, "会話の入力欄に「/」と呼び名を打つと使えます。{{名前}} と書いたところは、使うときに入力できます。{{CURRENT_DATE}} は今日の日付、{{CLIPBOARD}} はコピーした文になります。") { prompt(null) })
        for (p in lib.prompts()) add(item("/${p.command}　${p.title}", p.text.take(80), "直す" to { prompt(p) }, "削除" to { sure(p.title, "この定型文を消します。") { lib.deletePrompt(p.id) } }))

        add(head("記憶", R.drawable.ic_bookmark, "会話をまたいで覚えておくことです。「毎回伝える」は合わせて${Memory.ALWAYS_CHARS}字まで、ほかは関係する話のときだけ伝えます。") { memory(null) })
        add(card(switch("記憶を使う（標準はオフ）", app.settings.tuning.memory) { on -> app.settings.tuning = app.settings.tuning.copy(memory = on); app.chat.retune() },
            text("オンの間は、会話で「覚えておいて」と頼むこともできます。覚える前に、必ず内容を示して確認します。残さない会話でも、承認すれば記憶は残ります。", Type.Detail)))
        for (m in lib.memories()) add(item(m.text, if (m.always) "毎回伝える" else "関係するときに伝える", "直す" to { memory(m) }, "削除" to { sure(m.text, "この記憶を消します。") { lib.forget(m.id) } }, small = true))
    }

    private fun head(name: String, icon: Int, about: String, add: () -> Unit) = column(LinearLayout(this).apply {
        gravity = android.view.Gravity.CENTER_VERTICAL
        addView(picture(icon, 24)); addView(text(name, Type.Section), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
        addView(button("追加", icon = R.drawable.ic_add, small = true) { add() }.apply { contentDescription = "${name}を追加" })
    }, text(about, Type.Detail)).apply { setPadding(0, dp(20), 0, dp(10)) }

    private fun item(title: String, about: String, vararg actions: Pair<String, () -> Unit>, small: Boolean = false) = card(*listOfNotNull(text(title, if (small) Type.Small else Type.Title).apply { setTextColor(getColor(R.color.neutral)) }, about.ifEmpty { null }?.let { text(it, Type.Detail) },
        flow(*actions.map { (name, act) -> button(name, icon = ICONS[name] ?: 0, small = true) { act() }.apply { contentDescription = "${title.trim()}を$name" } }.toTypedArray())).toTypedArray()).apply {
        // 資料集の中の文書は、少し下げて示す
        if (actions.size == 1) (layoutParams as LinearLayout.LayoutParams).marginStart = dp(20)
    }

    private fun after(work: suspend () -> Unit) { app.scope.launch { work(); app.chat.refresh(); reload() } }
    private fun sure(name: String, message: String, work: suspend () -> Unit) = confirm("削除しますか", "「$name」\n$message", "削除") { after(work) }
    private fun model(id: String) = app.registry.spec(id)?.label

    private fun assistant(a: Assistant?, shelves: List<Collection>) {
        val models = listOf(null) + app.choices()
        val three = listOf("今の設定のまま", "入れる", "切る")
        fun at(b: Boolean?) = when (b) { null -> 0; true -> 1; false -> 2 }
        fun of(s: String) = when (s) { "1" -> true; "2" -> false; else -> null }
        form(if (a == null) "アシスタントを作る" else "アシスタントを直す", listOf(
            TextEntry("名前", a?.name.orEmpty(), "例: 英語の先生", 40, required = true),
            TextEntry("役割と答え方", a?.instructions.orEmpty(), "例: あなたは英語の先生です。間違いを1つずつ、やさしく直してください。", Library.MAX_INSTRUCTIONS, 5),
            ChoiceEntry("モデル", models.map { it?.label ?: "今の設定のまま" }, models.indexOfFirst { it?.id == a?.model }),
            ChoiceEntry("資料集", listOf("使わない") + shelves.map { it.name }, shelves.indexOfFirst { it.id == a?.collection } + 1),
            ChoiceEntry("Web", three, at(a?.web)), ChoiceEntry("じっくり", three, at(a?.deep)),
        ), about = "役割が長いほど、覚えておける会話が減ります。") { v ->
            after { lib.save(Assistant(a?.id ?: 0, v[0], v[1], models[v[2].toInt()]?.id, of(v[4]), of(v[5]), v[3].toInt().let { if (it == 0) null else shelves[it - 1].id })) }
            null
        }
    }

    private fun prompt(p: SavedPrompt?) = form(if (p == null) "定型文を作る" else "定型文を直す", listOf(
        TextEntry("呼び名", p?.command.orEmpty(), "例: 要約", 30, required = true), TextEntry("題名", p?.title.orEmpty(), "例: 文章を要約する", 60),
        TextEntry("本文", p?.text.orEmpty(), "例: 次の文を{{行数}}行で要約してください。\n{{CLIPBOARD}}", 4000, 5, required = true))) { v ->
        after { if (!lib.save(SavedPrompt(p?.id ?: 0, v[0], v[1], v[2]))) toast("保存できませんでした。同じ呼び名の定型文がすでにあるか、呼び名に使えない文字です。") }
        null
    }

    private fun memory(m: Memory?) = form(if (m == null) "記憶を足す" else "記憶を直す", listOf(
        TextEntry("覚えること", m?.text.orEmpty(), "例: 利用者は辛い物が苦手", Memory.MAX_CHARS, 3, required = true), CheckEntry("毎回伝える", m?.always ?: false))) { v ->
        after { if (m == null) lib.remember(v[0], v[1].toBoolean()) else lib.update(Memory(m.id, v[0], v[1].toBoolean())) }
        null
    }

    @Suppress("DEPRECATION")
    private fun choose() = try {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "text/*", "application/json", "application/xml", "application/octet-stream")).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), PICK)
    } catch (e: ActivityNotFoundException) { toast("ファイルを選ぶ画面を開けませんでした。") }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val target = adding ?: return
        if (requestCode != PICK || resultCode != RESULT_OK || data == null) return
        val uris = data.clipData?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
        working = "文書を読み取っています…"
        app.scope.launch {
            var problem: String? = null
            for (uri in uris) problem = try { app.shelve(target, uri) } catch (e: AttachException) { e.message } ?: problem
            working = problem
            app.chat.refresh(); reload()
        }
    }

    private companion object {
        const val PICK = 1
        val ICONS = mapOf("直す" to R.drawable.ic_edit, "名前" to R.drawable.ic_edit, "削除" to R.drawable.ic_delete, "外す" to R.drawable.ic_close, "文書を足す" to R.drawable.ic_file_text)
    }
}

/** 文書を写して資料集に入れる。入れられなければ、その理由を返す。 */
internal suspend fun HarnessApp.shelve(collection: Long, uri: android.net.Uri): String? = attachments.holding {
    val f = attachments.import(uri, excerpt = 0, pages = -1).single()
    when {
        f.kind != FileKind.Text -> { java.io.File(f.path).delete(); "「${f.name}」は画像なので、資料集には入れられません。会話に添付してください。" }
        !library.addFile(collection, f) -> { java.io.File(f.path).delete(); "「${f.name}」を入れると、資料集の上限を超えます。" }
        else -> null
    }
}

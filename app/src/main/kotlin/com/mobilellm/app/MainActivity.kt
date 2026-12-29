package com.mobilellm.app

import android.app.Activity
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.mobilellm.core.CancelReason
import com.mobilellm.core.EngineState
import com.mobilellm.core.FailReason
import com.mobilellm.core.FileKind
import com.mobilellm.core.FileRef
import com.mobilellm.core.LoadLevel
import com.mobilellm.core.Markdown
import com.mobilellm.core.ModelSpec
import com.mobilellm.core.Models
import com.mobilellm.core.Prompts
import com.mobilellm.core.ToolState
import com.mobilellm.core.TurnEnd
import com.mobilellm.core.TurnState
import com.mobilellm.data.SavedPrompt
import com.mobilellm.data.ShownTurn
import com.mobilellm.data.ToolRow
import com.mobilellm.tools.CalendarTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** 会話の画面。モデルの切り替え、文字の会話、中断、操作の承認を受け持つ。 */
class MainActivity : Activity() {
    private val app get() = application as HarnessApp
    private val chat get() = app.chat
    private var ui: CoroutineScope? = null

    private var follow = true
    private var restored: String? = null
    private lateinit var status: TextView
    private lateinit var alert: Alert
    private lateinit var lines: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var hello: View
    private lateinit var input: EditText
    private lateinit var composer: LinearLayout
    private lateinit var action: ImageButton
    private lateinit var more: Button
    private lateinit var picker: Button
    private lateinit var fresh: ImageButton
    private lateinit var card: LinearLayout
    private lateinit var files: Flow
    private lateinit var add: ImageButton
    private lateinit var deep: CheckBox
    private lateinit var web: CheckBox
    private lateinit var mic: ImageButton
    private lateinit var later: Button
    private lateinit var about: View
    private lateinit var who: Button
    private lateinit var shelf: Button
    private lateinit var private: CheckBox
    private lateinit var keep: Button
    private lateinit var suggest: LinearLayout
    private var prompts: List<SavedPrompt> = emptyList()

    /** 開いている「考えた過程」の行。 */
    private val opened = HashSet<Int>()
    private var openedIn: Long? = null
    private lateinit var cardText: TextView
    private lateinit var allow: Button
    private var shownCard: PendingApproval? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        picker = button("", Kind.Quiet) { chooseModel() }.apply { typeface = weight(700); isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE; maxWidth = dp(230) }
        status = text("", Type.Detail).apply { setPadding(dp(20), 0, dp(20), dp(6)); compoundDrawablePadding = dp(6) }
        alert = Alert(this, Tone.Notice).apply { say("") }
        lines = column().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        scroll = ScrollView(this).apply {
            addView(lines)
            // 利用者が上へ戻って読んでいる間は、勝手に下へ動かさない。下端まで戻せば、また追いかける
            setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_MOVE) follow = false; false }
            setOnScrollChangeListener { _, _, y, _, _ -> if (y + height >= lines.height - dp(8)) follow = true }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> toEnd() }
        }
        lines.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> toEnd() }
        hello = column(picture(R.drawable.ic_chat, 40, R.color.accent_text), text("何をしましょうか", Type.Heading).apply { gravity = Gravity.CENTER }, text("会話は、この端末の中だけに保存します。", Type.Small).apply { gravity = Gravity.CENTER }, gap = 6).apply { gravity = Gravity.CENTER; setPadding(dp(32), 0, dp(32), dp(32)) }
        more = button("", Kind.Secondary) { again() }.apply { visibility = View.GONE }
        card = approvalCard()
        files = flow().apply { setPadding(dp(4), dp(4), dp(4), 0); (layoutParams as LinearLayout.LayoutParams).topMargin = 0 }
        add = iconButton(R.drawable.ic_add, "添付") { addMenu() }
        deep = toggle("じっくり", R.drawable.ic_lightbulb) { app.settings.tuning = app.settings.tuning.copy(deep = it.isChecked); chat.retune() }
        web = toggle("Web", R.drawable.ic_globe_grid) { if (it.isChecked && !app.settings.explainedWeb) { it.isChecked = false; explainWeb() } else setWeb(it.isChecked) }
        mic = iconButton(R.drawable.ic_microphone, "音声") { listen() }
        input = field(hint = "メッセージ").apply { background = null; maxLines = 6; setPadding(dp(12), dp(10), dp(12), dp(6)); setOnFocusChangeListener { _, on -> composer.isActivated = on }; addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) { showSuggestions(); showLater(); showSend() }
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
        }) }
        suggest = column().apply { background = surface(R.color.elevated, 10, R.color.gray_300, 1); setPadding(dp(4), dp(4), dp(4), dp(4)); visibility = View.GONE }
        later = button("終わったら送る", Kind.Secondary, R.drawable.ic_clock) { val t = input.text.toString(); if (t.isNotBlank() && chat.state.value.busySince != null) { chat.queue(t); input.text.clear() } }.apply { visibility = View.GONE }
        who = button("", icon = R.drawable.ic_user_avatar, small = true) { chooseAssistant() }
        shelf = button("", icon = R.drawable.ic_folder, small = true) { chooseShelf() }
        private = toggle("残さない", R.drawable.ic_visibility_off) { chat.setTemporary(it.isChecked) }.apply { contentDescription = "この会話を残さない" }
        keep = button("残すことにする", small = true) { chat.keep() }
        about = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; setPadding(dp(16), 0, dp(16), 0); clipToPadding = false
            addView(LinearLayout(context).apply { listOf(who, shelf, private, keep).forEach { addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) }) } })
        }
        action = iconButton(R.drawable.ic_send, "送信", Kind.Accent) { if (chat.state.value.busySince != null) chat.stop() else submit() }
        fresh = iconButton(R.drawable.ic_new, "新しい会話") { begin() }
        composer = column(files, input, LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), 0, dp(4), dp(4))
            addView(add); addView(deep); addView(web, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(6) })
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f)); addView(mic); addView(action, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(4) })
        }).apply { background = fieldFace(16); setPadding(dp(2), dp(2), dp(2), dp(2)) }
        fun wide(top: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(dp(12), dp(top), dp(12), 0) }
        setPaddedContent(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(8), dp(8), 0)
                addView(iconButton(R.drawable.ic_menu_hamburger, "メニュー") { sideMenu() })
                addView(picker, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)); addView(View(context), LinearLayout.LayoutParams(0, 1, 1f)); addView(fresh)
            })
            addView(status)
            addView(about)
            addView(alert, wide(4))
            addView(FrameLayout(context).apply { addView(scroll); addView(hello, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER)) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(card, wide(4))
            addView(more, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(4) })
            addView(suggest, wide(4))
            addView(later, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.END; marginEnd = dp(12); topMargin = dp(4) })
            addView(composer, wide(6).apply { bottomMargin = dp(8) })
        })
    }

    private fun begin() { if (chat.state.value.busySince == null) { follow = true; chat.open(null) } }

    private fun chooseModel() = tray("モデル", app.choices().map { spec ->
        val about = when (spec) {
            Models.Gemma12B -> "正確さ優先。返答までに時間がかかります"
            Models.GemmaE2B -> "速さ優先。短い依頼や、急ぐときに"
            else -> "加えたモデル" + listOfNotNull(if (spec.tools) null else "ツールと Web", if (spec.seesImages) null else "画像").let { if (it.isEmpty()) "" else "。${it.joinToString("、")}は使えません" }
        }
        Item(spec.label, about = about, selected = spec.id == chat.state.value.wanted.id) { pick(spec) }
    } + Item("モデルを加える…", R.drawable.ic_add) { go(ModelsActivity::class.java) })

    /** 横から出る案内。別の画面と、最近の会話へ進む。 */
    private fun sideMenu() { ui?.launch {
        val recent = app.store.conversations("").take(RECENT); val c = chat.state.value
        side { d ->
            fun go(name: String, icon: Int, act: () -> Unit) = menuRow(Item(name, icon, act = act), d::dismiss)
            ScrollView(this@MainActivity).apply { addView(column(
                text(getString(R.string.app_name), Type.Section).apply { setPadding(dp(12), dp(8), dp(12), dp(10)) },
                go("新しい会話", R.drawable.ic_new) { if (c.busySince == null) begin() else toast(BUSY) }, go("会話の一覧", R.drawable.ic_chat) { go(ConversationsActivity::class.java) },
                go("メモ", R.drawable.ic_sticky_note) { go(NotesActivity::class.java) }, go("ライブラリ", R.drawable.ic_bookmark) { go(LibraryActivity::class.java) }, go("設定", R.drawable.ic_settings) { go(SettingsActivity::class.java) },
                *(if (recent.isEmpty()) emptyList() else listOf(View(context).apply { setBackgroundColor(getColor(R.color.gray_200)); layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { setMargins(dp(12), dp(10), dp(12), dp(10)) } },
                    text("最近の会話", Type.Detail).apply { typeface = weight(700); setPadding(dp(12), 0, dp(12), dp(4)) }) + recent.map { r ->
                    menuRow(Item(r.title, selected = r.id == c.conversation) { if (chat.state.value.busySince == null) { follow = true; chat.open(r.id) } else toast(BUSY) }, d::dismiss).apply { ((getChildAt(0) as LinearLayout).getChildAt(0) as TextView).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; textSize = 15f } }
                }).toTypedArray()).apply { setPadding(dp(8), dp(8), dp(8), dp(16)) }) }
        }
    } }

    override fun onStart() {
        super.onStart()
        val scope = CoroutineScope(Dispatchers.Main.immediate + Job()).also { ui = it }
        scope.launch { combine(chat.state, app.models.state, ::Pair).collect { (c, e) -> render(c, e) } }
        scope.launch { app.approvals.pending.collect(::showCard) }
        scope.launch { chat.refresh(); prompts = app.library.prompts(); showSuggestions() }
        scope.launch { app.voice.listening.collect { mic.name(if (it) "話し終える" else "音声"); mic.setImageResource(if (it) R.drawable.ic_stop else R.drawable.ic_microphone); mic.isSelected = it } }
        scope.launch { app.voice.speaking.collect { render(chat.state.value, app.models.state.value) } }
        scope.launch { app.monitor.load.collect { showStatus(chat.state.value, app.models.state.value) } }
        scope.launch {
            app.policy.permission.collect { if (it != null) requestPermissions(CalendarTools.PERMISSIONS.toTypedArray(), ASK_CALENDAR) }
        }
        // 12B は数十秒かかることがあるので、止まって見えないよう経過を示す
        scope.launch { while (true) { showStatus(chat.state.value, app.models.state.value); delay(1000) } }
    }

    private fun setWeb(on: Boolean) { web.isChecked = on; app.settings.tuning = app.settings.tuning.copy(web = on); chat.retune() }

    private fun chooseAssistant() { ui?.launch {
        val all = app.library.assistants()
        if (chat.state.value.busySince != null) return@launch
        pick("相手を選ぶ", listOf("標準のアシスタント") + all.map { it.name } + "新しく作る…", all.indexOfFirst { it.id == chat.state.value.assistant?.id } + 1) { i ->
            if (i > all.size) go(LibraryActivity::class.java) else {
                val a = if (i == 0) null else all[i - 1]
                chat.meet(a)
                if (a?.web == true && !app.settings.explainedWeb) explainWeb()
            }
        }
    } }

    private fun chooseShelf() { ui?.launch {
        val all = app.library.collections()
        if (chat.state.value.busySince != null) return@launch
        pick("この会話で使う資料集", listOf("使わない") + all.map { "${it.name}（${it.files}件）" } + "新しく作る…", all.indexOfFirst { it.id == chat.state.value.collection?.id } + 1) { i ->
            if (i > all.size) go(LibraryActivity::class.java) else chat.assign(chat.state.value.assistant, if (i == 0) null else all[i - 1])
        }
    } }

    /** 「/」で始まる入力の途中なら、合う定型文を出す。 */
    private fun showSuggestions() {
        val typed = Prompts.typing(input.text.toString())
        val hits = if (typed == null) emptyList() else prompts.filter { typed in it.command || typed in it.title.lowercase() }.sortedByDescending { it.command.startsWith(typed) }.take(4)
        suggest.removeAllViews()
        hits.forEach { p -> suggest.addView(menuRow(Item("/${p.command}", R.drawable.ic_prompt, p.title) { use(p) }) {}) }
        if (typed != null && prompts.isEmpty()) suggest.addView(text("定型文は、「ライブラリ」で作れます。", Type.Detail).apply { setPadding(dp(12), dp(8), dp(12), dp(8)) })
        suggest.visibility = if (suggest.childCount == 0) View.GONE else View.VISIBLE
    }

    private fun use(p: SavedPrompt) {
        val fields = Prompts.fields(p.text)
        fun put(values: Map<String, String>) {
            val text = Prompts.fill(p.text, java.time.LocalDateTime.now(), values) { clipboard() }
            input.setText(text); input.setSelection(text.length)
        }
        if (fields.isEmpty()) return put(emptyMap())
        form(p.title, fields.map { f ->
            when (f.kind) {
                Prompts.Kind.Select -> ChoiceEntry(f.name, f.options, f.options.indexOf(f.default))
                Prompts.Kind.Check -> CheckEntry(f.name, f.default == "true")
                else -> TextEntry(f.name, f.default.ifEmpty { if (f.kind == Prompts.Kind.Date) "${java.time.LocalDate.now()}" else "" }, f.hint, 2000, if (f.kind == Prompts.Kind.Area) 4 else 1, f.kind == Prompts.Kind.Number, f.required)
            }
        }, "入れる") { v ->
            put(fields.zip(v).associate { (f, x) -> f.name to when (f.kind) { Prompts.Kind.Select -> f.options[x.toInt()]; Prompts.Kind.Check -> if (x == "true") "はい" else "いいえ"; else -> x } })
            null
        }
    }

    private fun clipboard() = getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.take(8000).orEmpty()
    private fun copy(text: String) = getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("返答", text))

    private fun listen() {
        if (app.voice.listening.value) return app.voice.stopListening()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), ASK_VOICE)
        val before = input.text.toString()
        app.voice.listen({ heard -> input.setText(before + heard); input.setSelection(input.text.length) }, { download ->
            dialog("日本語の音声データを入れますか", "音声を端末の中だけで文字にするために、端末の音声認識の機能が、日本語のデータをダウンロードします。", yes = "入れる") { download(); chat.notice("音声データの取得を頼みました。終わってから、マイクのボタンを押してください。"); true }
        }) { chat.notice(it) }
    }

    /** 作り直す。予定の追加などが済んでいる依頼では、同じ操作を二重にしてしまうおそれがあるので、確かめる。 */
    private fun redo(t: ShownTurn, spec: ModelSpec?) {
        val acted = t.steps.flatMap { it.second }.any { it.name in WRITES && it.state !in setOf(ToolState.Denied, ToolState.Rejected) }
        if (!acted) return trySend(t.user, t.files, t.id, spec)
        dialog("作り直しますか", "この依頼では、予定の追加などの操作が済んでいます。作り直すと、同じ操作をもう一度しようとすることがあります。", yes = "作り直す") { trySend(t.user, t.files, t.id, spec); true }
    }

    /** 返答ごとの操作。 */
    private fun turnMenu(t: ShownTurn) {
        val others = app.choices().filter { it.id != (t.model ?: chat.state.value.wanted.id) }
        val idle = chat.state.value.busySince == null
        val m = Markdown.parse(t.end?.text.orEmpty())
        tray("この返答の操作", buildList {
            if (m.text.isNotBlank()) {
                if (m.blocks.isNotEmpty()) add(Item("コードをコピー", R.drawable.ic_copy) { copy(m.blocks.joinToString("\n\n")) })
                add(Item("読み上げる", R.drawable.ic_volume_two) { app.voice.speak(t.id, Markdown.spoken(t.end?.text.orEmpty())) { chat.notice(it) } })
                add(Item("メモに保存", R.drawable.ic_sticky_note) { ui?.launch { app.notes.save(t.user.lineSequence().first().take(30), m.text); toast("メモに保存しました。", Tone.Positive) } })
            }
            add(Item(if (others.size == 1) "${others[0].label} で作り直す" else "別のモデルで作り直す", R.drawable.ic_refresh, enabled = idle) { if (others.size == 1) redo(t, others[0]) else pick("どのモデルで作り直しますか", others.map { it.label }) { redo(t, others[it]) } })
            add(Item("発言を書き直して送る", R.drawable.ic_edit, enabled = idle) { chat.edit(t); input.setText(t.user); input.setSelection(input.text.length); input.requestFocus() })
            add(Item("ここから枝分かれ", R.drawable.ic_duplicate, "ここまでを引き継いだ、別の会話を作ります", enabled = idle) { follow = true; chat.fork(t.id) })
        })
    }

    /** 返答の下に出す、版の行き来と操作の行。 */
    private fun turnRow(t: ShownTurn, busy: Boolean): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        fun small(icon: Int, name: String, on: Boolean = true, act: () -> Unit) = addView(iconButton(icon, name) { act() }.apply { isEnabled = on; imageTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(getColor(R.color.disabled), getColor(R.color.subdued))) })
        val at = t.versions.indexOf(t.id); val reply = t.end?.text.orEmpty()
        if (t.versions.size > 1) {
            small(R.drawable.ic_chevron_left, "前の版", !busy && at > 0) { follow = false; chat.select(t.versions[at - 1]) }
            addView(text("${at + 1}/${t.versions.size}", Type.Detail))
            small(R.drawable.ic_chevron_right, "次の版", !busy && at < t.versions.lastIndex) { follow = false; chat.select(t.versions[at + 1]) }
        }
        if (app.voice.speaking.value == t.id) addView(button("読み上げを止める", icon = R.drawable.ic_stop, small = true) { app.voice.hush() })
        if (reply.isNotBlank()) small(R.drawable.ic_copy, "返答をコピー") { copy(Markdown.parse(reply).text); toast("コピーしました。") }
        small(R.drawable.ic_refresh, "作り直す", !busy) { redo(t, null) }
        small(R.drawable.ic_more, "この返答のほかの操作") { turnMenu(t) }
        app.registry.spec(t.model)?.let { addView(text(it.label, Type.Detail).apply { setPadding(dp(4), 0, 0, 0) }) }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16); marginStart = -dp(10) }
    }

    /** 初めて使うときに、何がどこへ送られるかを示して確かめる。 */
    private fun explainWeb() {
        val plan = SearchPlan.of(app.settings.search).map { it.label.substringBefore('（').removeSuffix(" だけ") }
        dialog("Web を調べますか",
            "モデルが必要だと判断したときに、端末の外と通信します。\n\n" +
                "・検索する語を、" + plan.first() + " へ送ります。使えないときは、" + plan.drop(1).joinToString("、").ifEmpty { "調べずに答えます" } + (if (plan.size > 1) " の順に送ります" else "") + "。送り先は「設定」で変えられます。\n" +
                "・検索する語はモデルが作るので、会話、記憶、資料の内容が含まれることがあります。個人的なことを話す会話では、切っておくほうが安全です。\n" +
                "・ページを読むときは、そのサイトに接続します。\n" +
                "・会話の全文、添付ファイル、資料、メモ、予定をそのまま送ることはありません。\n\n" +
                "検索した語と読んだページは、会話の中に記録として表示します。", yes = "使う") { app.settings.explainedWeb = true; setWeb(true); true }
    }

    private fun browse(url: String) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) return
        try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) } catch (e: ActivityNotFoundException) { }
    }

    private fun addMenu() {
        tray("添付", listOf(
            Item("写真を選ぶ", R.drawable.ic_image) { pickFile(Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*").putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 3)) },
            Item("ファイルを選ぶ", R.drawable.ic_file_text, "PDF、文章など") {
                pickFile(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "text/*", "image/*", "application/json", "application/xml", "application/octet-stream"))
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true))
            },
            Item("資料集を使う", R.drawable.ic_folder, "ライブラリにまとめた文書から答えます") { chooseShelf() }))
    }

    @Suppress("DEPRECATION")
    private fun pickFile(intent: Intent) = try { startActivityForResult(intent, PICK) } catch (e: ActivityNotFoundException) { Unit }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != PICK || resultCode != RESULT_OK || data == null) return
        val many = data.clipData?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).uri } }
        chat.attach(many ?: listOfNotNull(data.data))
    }

    override fun onStop() {
        app.voice.cancel()
        ui?.cancel()
        super.onStop()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        // 結果が空なら、画面の作り直しなどで中断されただけ。表示し直したときに改めて求める
        if (requestCode == ASK_VOICE) { if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) listen() else if (grantResults.isNotEmpty()) chat.notice("マイクが許可されていないため、音声入力を使えません。端末の設定から許可できます。") }
        if (requestCode == ASK_CALENDAR && grantResults.isNotEmpty()) app.policy.permission.value?.complete(Unit)
    }

    /** 何が起きるかは、検査済みの引数から作った文だけで示す。 */
    private fun approvalCard() = column().apply {
        visibility = View.GONE; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        setPadding(dp(16), dp(14), dp(16), dp(16)); background = surface(R.color.elevated, 16, R.color.notice_visual)
        addView(text("この操作を許可しますか", Type.Title).apply { setCompoundDrawablesRelative(icon(R.drawable.ic_alert_triangle, 20, R.color.notice_visual), null, null, null); compoundDrawablePadding = dp(8) })
        cardText = text("", Type.Body).also { addView(ScrollView(context).apply { addView(it) }) }
        allow = button("許可する", Kind.Accent) { shownCard?.respond(true) }.apply { filterTouchesWhenObscured = true }
        addView(flow(button("許可しない", Kind.Secondary) { shownCard?.respond(false) }, allow, end = true))
    }

    private fun showCard(p: PendingApproval?) {
        shownCard = p
        card.visibility = if (p == null) View.GONE else View.VISIBLE
        if (p == null) return
        cardText.text = p.request.preview
        // 別のボタンを押そうとした指で、そのまま許可してしまわないようにする
        allow.isEnabled = false
        allow.postDelayed({ if (shownCard === p) allow.isEnabled = true }, 700)
        follow = true
    }

    private fun again() {
        val t = chat.state.value.lines.lastOrNull()?.turn ?: return
        if (t.end is TurnEnd.Failed) trySend(t.user, t.files, t.id) else trySend("続きを書いてください。", emptyList())
    }

    /** 端末を休ませたい段階なら、理由を示して確かめてから送る。 */
    private fun trySend(text: String, files: List<FileRef>, replace: Long? = null, with: ModelSpec? = null, sent: () -> Unit = {}) {
        if (chat.state.value.busySince != null) return
        app.voice.cancel()
        fun go(hot: Boolean) { follow = true; chat.send(text, hot, files, replace, with); sent() }
        val d = app.monitor.last
        when (app.monitor.load.value) {
            LoadLevel.Normal, LoadLevel.Reduced -> go(false)
            LoadLevel.Stop -> dialog("いまは送れません", "端末がとても熱くなっています。冷えてから送ってください。", no = "閉じる")
            LoadLevel.Pause -> dialog("このまま続けますか", if (d.batteryPercent < 15 && !d.charging) "電池が残り${d.batteryPercent}%です。" else "端末が熱くなっています。冷えるまで待つことを勧めます。", yes = "続ける", no = "あとにする") { go(true); true }
        }
    }

    private fun pick(spec: ModelSpec) {
        if (chat.state.value.busySince == null) chat.choose(spec)
    }

    private fun toEnd() { if (follow) scroll.post { scroll.scrollTo(0, lines.height) } }

    private fun submit() {
        val files = chat.state.value.attached
        if (chat.state.value.attaching || (input.text.isBlank() && files.isEmpty())) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !app.settings.askedNotifications) {
            app.settings.askedNotifications = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), ASK_NOTIFY)
        }
        trySend(input.text.toString(), files, chat.state.value.editing) { input.text.clear() }
    }

    private fun render(c: ChatState, e: EngineState) {
        val busy = c.busySince != null
        picker.text = c.wanted.label; picker.mark(0, end = R.drawable.ic_chevron_down); picker.contentDescription = "モデル: ${c.wanted.label}"; picker.isEnabled = !busy
        fresh.isEnabled = !busy
        showSend()
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val end = c.lines.lastOrNull { it.turn == null }?.end
        // 操作が済んでいるかもしれない依頼は、丸ごとのやり直しを勧めない
        val acted = c.lines.takeLastWhile { !it.fromUser }.any { it.tool != null && it.tool.state !in setOf(ToolState.Denied, ToolState.Rejected) }
        more.text = if (end is TurnEnd.Failed) "もう一度試す" else "続きを書く"
        more.visibility = if (!busy && ((end is TurnEnd.Failed && !acted) || (end as? TurnEnd.Completed)?.truncated == true)) View.VISIBLE else View.GONE
        if (c.draft != null && c.draft != restored) { restored = c.draft
            // 書きかけの文があっても、戻す文を捨てない
            val typed = input.text.toString()
            if (typed.isBlank()) input.setText(c.draft) else if (c.draft !in typed) input.setText("${c.draft}\n$typed")
            input.setSelection(input.text.length)
        }
        if (c.draft == null) restored = null

        deep.isChecked = app.settings.tuning.deep
        web.isChecked = app.settings.tuning.web
        add.isEnabled = !c.attaching && !busy
        showFiles(c)
        showLater()
        val blank = c.lines.isEmpty() && !busy
        hello.visibility = if (blank) View.VISIBLE else View.GONE
        about.visibility = if (blank || c.assistant != null || c.collection != null || c.temporary) View.VISIBLE else View.GONE
        who.text = c.assistant?.name?.take(12) ?: "標準の相手"; who.isEnabled = !busy
        shelf.text = c.collection?.name?.take(10) ?: "資料なし"; shelf.isEnabled = !busy
        private.isChecked = c.temporary; private.isEnabled = c.conversation == null && !busy
        keep.visibility = if (c.temporary && c.conversation != null) View.VISIBLE else View.GONE; keep.isEnabled = !busy
        if (openedIn != c.conversation) { openedIn = c.conversation; opened.clear() }
        while (lines.childCount > c.lines.size) lines.removeViewAt(lines.childCount - 1)
        c.lines.forEachIndexed { i, line ->
            if (line.turn != null) {
                val key = Triple(line.turn, busy, app.voice.speaking.value == line.turn.id)
                if (lines.getChildAt(i)?.tag != key) { if (i < lines.childCount) lines.removeViewAt(i); lines.addView(turnRow(line.turn, busy).apply { tag = key }, i) }
                return@forEachIndexed
            }
            if (line.spoken) {
                if (lines.getChildAt(i) !is Reply) { if (i < lines.childCount) lines.removeViewAt(i); lines.addView(Reply(this) { copy(it); toast("コピーしました。") }, i) }
                (lines.getChildAt(i) as Reply).show(describe(line))
                return@forEachIndexed
            }
            if (lines.getChildAt(i).let { it != null && it !is Bubble }) lines.removeViewAt(i)
            val view = if (i < lines.childCount && lines.getChildAt(i) is Bubble) lines.getChildAt(i) as Bubble else bubble().also { lines.addView(it, i) }
            val text = if (line.thought != null) describeThought(line.thought, i in opened, busy && c.lines.drop(i).none { it.spoken }) else describe(line)
            view.dress(if (line.thought != null) Look.Thought else if (line.tool != null) Look.Record else Look.Mine)
            view.mark = if (line.thought != null) R.drawable.ic_lightbulb else line.tool?.let { toolIcon(it) } ?: 0
            view.tail = if (line.thought == null) 0 else if (i in opened) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down
            if (view.raw != text) { view.raw = text; view.text = text }
            val url = line.tool?.source?.substringAfter('\n', "")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            val pages = line.tool?.takeIf { it.name == "web_search" }?.source?.lines()?.filter { '\t' in it }?.map { it.substringBefore('\t') to it.substringAfter('\t') }.orEmpty()
            view.setTextIsSelectable(line.thought == null && url == null && pages.isEmpty())
            view.setOnClickListener(when {
                line.thought != null -> View.OnClickListener { if (!opened.remove(i)) opened += i; follow = false; render(chat.state.value, app.models.state.value) }
                url != null -> View.OnClickListener { browse(url) }
                pages.isNotEmpty() -> View.OnClickListener { tray("ブラウザーで開くページ", pages.map { (t, u) -> Item(t, R.drawable.ic_open_in, android.net.Uri.parse(u).host.orEmpty()) { browse(u) } }) }
                else -> null
            })
            view.isClickable = line.thought != null || url != null || pages.isNotEmpty()
            showPicture(view, line.files.firstOrNull { it.kind == FileKind.Image }?.path)
            view.contentDescription = (if (line.fromUser) "自分: " else if (line.tool != null) "記録: " else "") + view.text
        }
        showStatus(c, e)
    }

    private enum class Look { Mine, Record, Thought }

    /** 会話の中の1つ。モデルの返答は [Reply] で出す。[raw] は、出している文。[mark] は文の前、[tail] は右端に置くアイコン。 */
    private class Bubble(context: Context) : TextView(context) {
        var raw: String? = null; var picture: String? = null
        var mark = 0; set(v) { if (field != v) { field = v; front = art(v); invalidate() } }
        var tail = 0; set(v) { if (field != v) { field = v; back = art(v); invalidate() } }
        private var front: Drawable? = null; private var back: Drawable? = null
        private var look: Look? = null
        private fun art(id: Int) = if (id == 0) null else context.icon(id, 18, R.color.subdued)

        fun dress(l: Look) {
            if (look == l) return
            look = l; val note = l == Look.Record || l == Look.Thought
            type(if (note) Type.Detail else Type.Body)
            background = when (l) { Look.Mine -> context.surface(R.color.gray_100, 16); else -> context.surface(R.color.layer_1, 10) }
            fun d(v: Int) = context.dp(v)
            when (l) { Look.Mine -> setPadding(d(16), d(9), d(16), d(9)); Look.Record -> setPadding(d(40), d(9), d(12), d(9)); Look.Thought -> setPadding(d(40), d(9), d(38), d(9)) }
            layoutParams = LinearLayout.LayoutParams(if (l == Look.Mine) WRAP_CONTENT else MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(if (note) 8 else 12); if (l == Look.Mine) { gravity = Gravity.END; marginStart = d(48) } }
        }

        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            fun put(d: Drawable?, x: Int) { if (d != null) { c.save(); c.translate(x.toFloat(), paddingTop + (lineHeight - d.bounds.height()) / 2f); d.draw(c); c.restore() } }
            put(front, context.dp(12)); put(back, width - context.dp(12 + 18))
        }
    }

    private fun bubble() = Bubble(this).apply { setTextIsSelectable(true) }

    private fun toolIcon(t: ToolRow) = when (t.name) {
        "search_notes", "save_note" -> R.drawable.ic_sticky_note; "set_timer" -> R.drawable.ic_clock; "list_events", "add_event" -> R.drawable.ic_calendar_day
        "web_search", "read_page" -> R.drawable.ic_globe_grid; "remember" -> R.drawable.ic_bookmark; "read_file" -> R.drawable.ic_file_text; else -> R.drawable.ic_tools
    }

    /** 入力欄の上に、これから送るファイルを並べる。押すと外せる。 */
    private fun showFiles(c: ChatState) {
        val tags = listOfNotNull(
            c.queued?.let { Triple("終わったら送る: ${it.take(16)}", R.drawable.ic_clock) { input.setText(c.queued); chat.queue(null) } },
            c.editing?.let { Triple("発言を書き直し中", R.drawable.ic_edit) { chat.edit(null); input.text.clear() } }) +
            c.attached.map { f -> Triple(f.name + if (f.kind == FileKind.Text) "（約${f.chars}字）" else "", if (f.kind == FileKind.Image) R.drawable.ic_image else R.drawable.ic_file_text) { chat.detach(f) } }
        val key = tags.map { it.first } + c.attaching.toString()
        if (files.tag == key) return
        files.tag = key; files.removeAllViews()
        tags.forEach { (name, icon, undo) -> files.addView(tag(name, icon, "$name。押すと取り消します", undo)) }
        if (c.attaching) files.addView(tag("ファイルを読み取っています…", R.drawable.ic_file, "ファイルを読み取っています", null))
        files.visibility = if (files.childCount == 0) View.GONE else View.VISIBLE
    }

    /** 送れるものがないときは、送信を押せないようにする。返答の途中は、中断に変わる。 */
    private fun showSend() {
        val c = chat.state.value; val busy = c.busySince != null
        val name = if (busy) "中断" else "送信"
        if (action.contentDescription != name) { action.name(name); action.setImageResource(if (busy) R.drawable.ic_stop else R.drawable.ic_send) }
        action.isEnabled = if (busy) c.stopping == null else !c.attaching && (input.text.isNotBlank() || c.attached.isNotEmpty())
    }

    private fun showLater() {
        val c = chat.state.value
        later.visibility = if (c.busySince != null && c.stopping == null && c.queued == null && input.text.isNotBlank()) View.VISIBLE else View.GONE
    }

    private fun kind(f: FileRef) = if (f.kind == FileKind.Image) "画像: " else "文書: "

    private fun showPicture(view: Bubble, path: String?) {
        if (view.picture == path) return
        view.picture = path
        val b = path?.let { android.graphics.BitmapFactory.decodeFile(it, android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 }) }
        view.setCompoundDrawablesWithIntrinsicBounds(null, b?.let { android.graphics.drawable.BitmapDrawable(resources, it).apply { setTargetDensity(resources.displayMetrics.densityDpi / 2) } }, null, null)
        view.compoundDrawablePadding = dp(6)
    }

    /** 考えている間は最後の部分だけを見せ、終わったら畳む。 */
    private fun describeThought(t: String, open: Boolean, live: Boolean): String = when {
        open -> "考えた過程\n${t.trim()}"
        live -> "考えています\n…${t.trim().takeLast(120).replace('\n', ' ')}"
        else -> "考えた過程（${t.trim().length}字）"
    }

    private fun describe(line: Line): String {
        line.tool?.let { return describe(it) }
        if (line.files.isNotEmpty()) return line.files.joinToString("\n") { kind(it) + it.name } + "\n" + line.text
        val note = when (val end = line.end) {
            is TurnEnd.Completed -> if (end.truncated) "（長さの上限で途切れました）" else if (end.text.isBlank()) "（返答の文章はありません。操作の結果は、上の記録のとおりです）" else ""
            is TurnEnd.Cancelled -> when (end.reason) {
                CancelReason.User -> "（中断しました）"
                CancelReason.TimeLimit -> "（時間の上限に達したため中断しました）"
                CancelReason.Overheat -> "（端末が熱くなったため中断しました）"
                CancelReason.AppClosed -> "（アプリが終了したため、途中で終わりました）"
            }
            is TurnEnd.Failed -> when (end.reason) {
                FailReason.NotActed -> "（操作したように答えていますが、実際には何も実行していません。もう一度送ってください）"
                FailReason.ContextFull -> "（発言が長すぎます）"
                FailReason.EngineBroken -> "（モデルの異常で失敗しました。もう一度送ってください）"
                FailReason.EmptyReply -> "（返答がありませんでした。もう一度送ってください）"
                else -> "（うまく処理できませんでした）"
            }
            null -> ""
        }
        return listOf(line.text.trimEnd(), note).filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun showStatus(c: ChatState, e: EngineState) {
        val seconds = c.busySince?.let { "　${(System.currentTimeMillis() - it) / 1000}秒" }.orEmpty()
        val model = when (e) {
            EngineState.Unloaded -> "モデルは未読み込み（送信すると読み込みます）"
            is EngineState.Loading -> "${e.spec.label} を読み込み中"
            is EngineState.Ready -> if (e.spec == e.wanted) "${e.spec.label} 準備完了" else when (e.spec) {
                Models.GemmaE2B -> "12B を使えないため、軽いモデル（E2B）で動作中"
                else -> "CPU で動作中（遅くなります）"
            }
            is EngineState.Failed -> "読み込み失敗"
        }
        val work = when {
            c.stopping != null -> "中断しています"
            c.turn == TurnState.Preparing -> "会話を準備中"
            c.turn == TurnState.Generating -> if (c.lines.lastOrNull()?.let { !it.spoken } != false) (if (app.tuning.deep || app.tuning.thinkingTokens > 0) "入力を読んで考えています" else "入力を読んでいます") else "返答を書いています"
            c.turn is TurnState.Reviewing -> "答えを確かめています（${(c.turn as TurnState.Reviewing).round}回目）"
            (c.turn as? TurnState.RunningTool)?.name in listOf("web_search", "read_page") -> "Web を調べています"
            c.turn is TurnState.AwaitingApproval -> "許可を待っています"
            c.turn is TurnState.AwaitingPermission -> "端末の許可を待っています"
            c.turn is TurnState.Checking || c.turn is TurnState.RunningTool -> "操作を処理しています"
            c.tidying -> if (c.busySince != null) "会話の整理が終わるのを待っています" else "会話を整理しています"
            c.turn == TurnState.Paused -> "端末を休ませています（熱か電池のため）"
            else -> null
        }
        val text = listOfNotNull(model, work).joinToString("・") + seconds
        val color = when { e is EngineState.Failed -> R.color.negative_visual; c.busySince != null || e is EngineState.Loading || c.tidying -> R.color.informative_visual; e is EngineState.Ready -> R.color.positive_visual; else -> R.color.neutral_visual }
        if (status.tag != color) { status.tag = color; status.setCompoundDrawablesRelative(surface(color, 5).apply { setSize(dp(10), dp(10)); setBounds(0, 0, dp(10), dp(10)) }, null, null, null) }
        if (status.text.toString() != text) status.text = text
        val broken = stuck(c)
        alert.say(listOfNotNull(c.notice, hot(e), broken).joinToString("\n"), if (broken != null) Tone.Negative else if (hot(e) != null) Tone.Notice else Tone.Informative)
    }

    /** 推論のライブラリが、まれに戻ってこなくなることがある。中断も効かないので、開き直してもらう。 */
    private fun stuck(c: ChatState): String? {
        val now = System.currentTimeMillis()
        val waiting = c.turn is TurnState.AwaitingApproval || c.turn is TurnState.AwaitingPermission || c.turn == TurnState.Paused
        // 考える量を増やすと制限時間も延びるので、それより十分に長く待つ
        val patience = app.tuning.apply(c.wanted).limits.turnTime.inWholeMilliseconds + 10 * 60_000
        val long = c.stopping?.let { now - it > 60_000 } ?: (!waiting && c.busySince != null && now - c.busySince > patience)
        return if (long) "応答がありません。アプリを終了して開き直してください。会話は残っています。" else null
    }

    private fun hot(e: EngineState): String? = when {
        app.monitor.load.value == LoadLevel.Normal -> null
        app.monitor.last.powerSave && (app.monitor.last.headroom ?: 0f) < 0.8f -> "省電力モードのため、返答を短めにしています。"
        (e as? EngineState.Ready)?.spec == Models.Gemma12B -> "端末の負担を減らすため、返答を短めにしています。E2B に切り替えると軽くなります。"
        else -> "端末の負担を減らすため、返答を短めにしています。"
    }

    private fun describe(t: ToolRow): String {
        val a = runCatching { Json.parseToJsonElement(t.args).jsonObject }.getOrNull()
        fun v(k: String) = (a?.get(k) as? JsonPrimitive)?.content ?: "？"
        val what = when (t.name) {
            "search_notes" -> "メモの検索「${v("query")}」"
            "save_note" -> "メモの保存「${v("title")}」"
            "set_timer" -> "タイマー ${v("minutes")}分"
            "list_events" -> "予定の参照 ${v("from")}〜${v("to")}"
            "add_event" -> "予定の追加 ${v("date")} ${v("start")}〜${v("end")}「${v("title")}」"
            "web_search" -> "Web の検索「${v("query")}」"
            "read_page" -> "ページの読み取り「${t.source?.substringBefore('\n') ?: v("page")}」"
            "remember" -> "記憶「${v("fact")}」"
            "read_file" -> "添付や資料の読み取り「${v("looking_for")}」"
            else -> t.name
        }
        return "$what: " + when (t.state) {
            ToolState.Done -> if (t.name == "read_page") "完了\n${t.source?.substringAfter('\n').orEmpty()}" else if (t.name == "web_search" && t.source != null) "完了\n" + t.source!!.lines().joinToString("\n") { l -> if ('\t' in l) "・${l.substringBefore('\t')}（${android.net.Uri.parse(l.substringAfter('\t')).host}）" else l } else if (t.name == "set_timer") "時計アプリに依頼" else "完了"
            ToolState.Denied -> "許可されなかったため、実行していません"
            ToolState.Rejected -> "実行していません"
            ToolState.Failed -> "失敗"
            ToolState.Unknown -> "結果が不明です。実際に反映されたか確認してください"
            ToolState.Waiting, ToolState.Running -> "処理中"
        }
    }

    private companion object {
        const val ASK_CALENDAR = 1
        const val ASK_NOTIFY = 2
        const val PICK = 3
        const val ASK_VOICE = 4
        const val RECENT = 12
        const val BUSY = "返答の途中です。終わってから操作してください。"
        val WRITES = setOf("save_note", "set_timer", "add_event", "remember")
    }
}

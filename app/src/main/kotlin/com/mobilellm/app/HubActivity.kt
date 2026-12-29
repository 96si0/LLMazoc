package com.mobilellm.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import com.mobilellm.core.EngineKind
import com.mobilellm.models.DownloadException
import com.mobilellm.models.Fit
import com.mobilellm.models.Hub
import com.mobilellm.models.HubFile
import com.mobilellm.models.HubListing
import com.mobilellm.models.HubRepo
import com.mobilellm.models.ModelEntry
import com.mobilellm.models.UnusableModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Hugging Face でモデルを探し、使えるかを確かめてから加える。 */
class HubActivity : RowsActivity() {
    override val heading = "Hugging Face から探す"
    private lateinit var words: EditText

    /** 調べている間や、うまくいかなかったときに見せる文。 */
    private var said: Pair<String, Tone>? = null
    private var found: List<HubRepo>? = null
    private var engine = EngineKind.LiteRt
    private var listing: HubListing? = null

    /** ファイルごとに、加えられる形か、使えない理由。まだ調べていなければ入っていない。 */
    private val checked = HashMap<String, Result<ModelEntry>>()
    private var work: kotlinx.coroutines.Job? = null

    override fun top() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(8))
        words = field(hint = "名前、またはページの URL", name = "モデルを探す", max = 300).apply {
            isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_SEARCH; setCompoundDrawablesRelative(icon(R.drawable.ic_search), null, null, null); compoundDrawablePadding = dp(10)
            setOnEditorActionListener { _, _, _ -> look(); true }
        }
        addView(words)
        // 切り替えたら、前の形式の結果を消して探し直す
        addView(flow(segments("探す形式", listOf("LiteRT-LM 形式", "GGUF 形式"), FORMATS.indexOf(engine)) { engine = FORMATS[it]; work?.cancel(); said = null; found = null; listing = null; reload(); look() },
            button("探す", Kind.Accent, R.drawable.ic_search, small = true) { look() }))
    }

    private fun look() {
        val t = words.text.toString().trim(); if (t.isEmpty()) return
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(words.windowToken, 0)
        val repo = Hub.repo(t)
        if (repo != null) open(repo) else run("探しています…") { found = app.hub.search(t, engine); listing = null; if (found!!.isEmpty()) "見つかりませんでした。別の語で探すか、ページの URL を貼り付けてください。" to Tone.Notice else null }
    }

    private fun open(repo: String) = run("調べています…") {
        listing = null; checked.clear()
        val l = app.hub.list(repo); listing = l
        reload()
        coroutineScope {
            val turn = Semaphore(4)
            l.files.take(MAX_FILES).forEach { f -> async { turn.withPermit {
                checked[f.path] = try { Result.success(app.hub.inspect(f)) } catch (e: UnusableModel) { Result.failure(e) } catch (e: DownloadException) { Result.failure(e) }
            } } }
        }
        null
    }

    private fun run(doing: String, act: suspend () -> Pair<String, Tone>?) {
        work?.cancel(); said = doing to Tone.Informative; reload()
        work = app.scope.launch {
            said = try { act() } catch (e: CancellationException) { throw e } catch (e: DownloadException) { explain(e) to Tone.Negative }
            reload()
        }
    }

    private fun explain(e: DownloadException) = when (e) {
        is DownloadException.Locked -> "見つからないか、利用に配布元の許可が要ります。名前を確かめてください。許可が要るモデルなら、「API キー」の画面で Hugging Face のアクセストークンを入れてください。"
        is DownloadException.Interrupted -> "通信できませんでした。回線を確かめて、もう一度試してください。"
        else -> "調べられませんでした。${e.message}"
    }

    override fun onDestroy() { if (isFinishing) work?.cancel(); super.onDestroy() }

    override suspend fun rows(): List<View> = buildList {
        if (said == null && found == null && listing == null) add(text("モデルを探します。LiteRT-LM 形式（.litertlm）は速く、画像も読めるものがあります。GGUF 形式（.gguf）は種類が多い代わりに、画像は読めません。探す語は Hugging Face に送られます。会話やメモは送りません。").apply { setPadding(0, 0, 0, dp(12)) })
        said?.let { (t, tone) -> add(Alert(this@HubActivity, tone).apply { say(t); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) } }) }
        val l = listing
        if (l != null) {
            if (found != null) add(flow(button("探した結果に戻る", icon = R.drawable.ic_chevron_left, small = true) { work?.cancel(); said = null; listing = null; reload() }))
            add(section(l.id, "ライセンス: ${l.license.ifEmpty { "記載なし" }}" + if (l.gated) "\n利用には、配布元のページでの同意と、アクセストークンが要ります。" else ""))
            add(flow(button("配布元のページ", icon = R.drawable.ic_open_in, small = true) { browse("https://huggingface.co/${l.id}") }, *(if (l.gated && app.settings.hubToken == null) arrayOf(button("トークンを入れる", icon = R.drawable.ic_key, small = true) { go(ApiKeysActivity::class.java) }) else emptyArray())))
            if (l.files.isEmpty()) add(text("このアプリで使える形式（.litertlm か .gguf）のファイルがありません。" + (if (l.others.isEmpty()) "" else "置いてあるのは ${l.others.joinToString("、")} です。") + "同じモデルを変換したものが、litert-community などで配られていることがあります。").apply { setPadding(0, dp(12), 0, 0) })
            // 使えるものを先に出す
            l.files.take(MAX_FILES).sortedBy { f -> checked[f.path].let { if (it == null) 1 else if (it.isSuccess) 0 else 2 } }.forEach { add(file(it)) }
            if (l.files.size > MAX_FILES) add(text("ほかに ${l.files.size - MAX_FILES}件あります。", Type.Detail))
        } else found?.forEach { r -> add(link(R.drawable.ic_data, r.id, "ダウンロード ${"%,d".format(r.downloads)}回・${r.license.ifEmpty { "ライセンスの記載なし" }}" + if (r.gated) "・同意が必要" else "") { open(r.id) }) }
    }

    private fun file(f: HubFile) = card().apply {
        val r = checked[f.path]
        addView(text(f.path, Type.Title)); addView(text(bytesText(f.bytes), Type.Detail))
        val e = r?.getOrNull()
        if (r == null) addView(text("確かめています…", Type.Small))
        else if (e == null) addView(text(r.exceptionOrNull().let { if (it is DownloadException) explain(it) else it?.message.orEmpty() }, Type.Small))
        else {
            val known = app.registry.same(f.sha256)
            val fit = Fit.of(f.bytes, app.memory)
            addView(text(abilities(e), Type.Small).apply { setTextColor(getColor(R.color.neutral)) })
            warning(f, fit)?.let { addView(Alert(context, if (fit == Fit.TooBig) Tone.Negative else Tone.Notice).apply { say(it); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) } }) }
            if (known != null) addView(text("すでに「モデル」の一覧にあります（${known.title}）。", Type.Small).apply { setPadding(0, dp(8), 0, 0) })
            else if (fit != Fit.TooBig) addView(flow(button("加えて取得", Kind.Accent, R.drawable.ic_download) { confirmAdd(e, fit) }))
        }
    }

    private fun warning(f: HubFile, fit: Fit): String? = listOfNotNull(
        when (fit) {
            Fit.Fine -> null
            Fit.Tight -> "12B と同じくらいの大きさです。使っている間、メモリの余裕がほとんどなくなります。"
            Fit.Unlikely -> "この端末のメモリ（${bytesText(app.memory)}）に対して大きく、読み込めない見込みです。"
            Fit.TooBig -> "この端末のメモリ（${bytesText(app.memory)}）に入りません。"
        },
        if (Regex("(?i)mac[-_]gpu").containsMatchIn(f.path)) "名前から見て、Mac の GPU 向けのファイルです。" else null).joinToString("\n").ifEmpty { null }

    private fun confirmAdd(e: ModelEntry, fit: Fit) = startModel(e, "加えて取得しますか", if (fit == Fit.Unlikely) "読み込めない見込みの大きさです。\n\n" else "") { app.registry.add(e) }

    private fun browse(url: String) = try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: ActivityNotFoundException) { toast("ブラウザーを開けませんでした。") }

    private companion object { const val MAX_FILES = 24; val FORMATS = listOf(EngineKind.LiteRt, EngineKind.LlamaCpp) }
}

/** モデルでできることを、短い文にする。 */
internal fun abilities(e: ModelEntry): String = listOfNotNull(
    "文字の会話", if (e.spec.seesImages) "画像" else null, if (e.spec.tools) "ツールと Web" else null, if (e.spec.thinking) "じっくり" else null,
    if (e.spec.mtp) "MTP" else null).joinToString("・") + "\nエンジン: ${e.spec.engine.label}・動かす場所: ${if (e.spec.compute == com.mobilellm.core.Compute.Gpu) "GPU" else "CPU"}・context_length: 最大${e.spec.maxContextTokens}"

/** 容量と回線を確かめてから、ダウンロードを始める。[before] は、始める直前に行うこと。 */
internal fun android.app.Activity.startModel(entry: ModelEntry, title: String, lead: String = "", before: () -> ModelEntry = { entry }) {
    val app = application as HarnessApp
    val left = entry.bytes - ((app.files.status(entry) as? com.mobilellm.models.FileStatus.Partial)?.bytes ?: 0)
    val metered = app.downloads.onMetered()
    fun begin(allowMetered: Boolean) {
        val e = before()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        app.downloads.start(e, allowMetered)
        if (this is HubActivity) { go(ModelsActivity::class.java); finish() }
    }
    dialog(title, lead + "${entry.title}\n容量: ${bytesText(left)}\n配布元: ${entry.repo}（Hugging Face）\nライセンス: ${entry.license.ifEmpty { "記載なし。配布元のページで確かめてください" }}\n\n" +
        if (metered) "いまはモバイル回線などの従量制の回線です。このまま取得すると、通信量が ${bytesText(left)} かかります。" else "Wi-Fi など、従量制でない回線だけで取得します。",
        yes = if (metered) "この回線で取得" else "取得", other = if (metered) "Wi-Fi を待つ" to { begin(false) } else null) { begin(metered); true }
}

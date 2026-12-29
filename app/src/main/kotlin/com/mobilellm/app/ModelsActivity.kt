package com.mobilellm.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.ProgressBar
import com.mobilellm.core.Compute
import com.mobilellm.core.EngineState
import com.mobilellm.core.Models
import com.mobilellm.models.FileStatus
import com.mobilellm.models.ModelEntry
import com.mobilellm.models.ModelRegistry
import com.mobilellm.models.OwnSettings
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** モデルの取得、取り込み、設定、削除。 */
class ModelsActivity : RowsActivity() {
    override val heading = "モデル"
    override fun corner() = button("加える", Kind.Accent, R.drawable.ic_add) { add() }
    private var shown: List<Any?> = emptyList()
    private val area by lazy { column() }
    private val taking by lazy { column() }

    override suspend fun rows(): List<View> {
        shown = emptyList(); render(app.registry.entries.value, app.downloads.state.value)
        return listOf(text("取得したファイルは、内容を照合してから使います。会話やメモは送信しません。").apply { setPadding(0, 0, 0, dp(12)) }, taking, area)
    }

    override fun onStart() {
        super.onStart()
        ui?.launch { combine(app.registry.entries, app.downloads.state, ::Pair).collect { (e, d) -> render(e, d) } }
        ui?.launch { app.imports.state.collect { showImport(it); if (it?.busy == false) render(app.registry.entries.value, app.downloads.state.value) } }
    }

    private fun add() = tray("モデルを加える", listOf(
        Item("Hugging Face から探す", R.drawable.ic_download, "名前で探すか、ページの URL を貼り付けます") { go(HubActivity::class.java) },
        Item("端末のファイルを選ぶ", R.drawable.ic_file, "取得済みの .litertlm か .gguf を取り込みます") { ask(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), FILE) },
        Item("フォルダーから探す", R.drawable.ic_folder, "選んだフォルダーの中の .litertlm と .gguf を一覧にします") { ask(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), FOLDER) }))

    @Suppress("DEPRECATION")
    private fun ask(intent: Intent, code: Int) { try { startActivityForResult(intent, code) } catch (e: ActivityNotFoundException) { toast("ファイルを選ぶ画面を開けませんでした。", Tone.Negative) } }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        app.scope.launch {
            if (requestCode == FILE) return@launch confirmImport(app.imports.look(uri))
            val all = runCatching { app.imports.search(uri) }.getOrElse { return@launch toast("このフォルダーは読めませんでした。", Tone.Negative) }
            when (all.size) {
                0 -> dialog("見つかりませんでした", "選んだフォルダーに、使える形式（.litertlm か .gguf）のファイルはありません。いくつかに分けられた .gguf は使えません。", no = "閉じる")
                1 -> confirmImport(all[0])
                else -> pick("取り込むファイル", all.map { "${it.name}（${bytesText(it.bytes)}）" }) { confirmImport(all[it]) }
            }
        }
    }

    private fun confirmImport(f: Local) {
        if (isFinishing || isDestroyed) return
        dialog("取り込みますか", "${f.name}${if (f.bytes > 0) "\n容量: ${bytesText(f.bytes)}" else ""}\n\nアプリの中に写しを作ります。もとのファイルは残るので、要らなければ後で消してください。\n\n信頼できる配布元のファイルだけを使ってください。", yes = "取り込む") {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
            if (!app.imports.start(f)) toast("ほかのファイルを取り込んでいます。終わってから試してください。")
            true
        }
    }

    private fun showImport(s: Imports.State?) {
        taking.removeAllViews(); if (s == null) return
        if (!s.busy) return taking.addView(Alert(this, s.tone).apply { say(s.said!!); layoutParams = android.widget.LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) } })
        taking.addView(card(text(s.name, Type.Title), text(s.progress?.let(::progressText) ?: "ファイルを確かめています", Type.Small), progress().apply { progress = s.progress?.let { (it.done * 1000 / it.total).toInt() } ?: 0 },
            flow(button("中止", icon = R.drawable.ic_stop) { app.imports.stop() })))
    }

    private fun render(entries: List<ModelEntry>, states: Map<String, DownloadState>) {
        // 進み具合だけが変わったときは、押している途中のボタンを作り直さない
        val shape = entries.map { listOf(it, app.files.status(it)::class, states[it.spec.id]?.let { s -> s::class }) }
        if (shape != shown) {
            shown = shape
            area.removeAllViews()
            entries.forEach { area.addView(row(it, states[it.spec.id])) }
        }
        for (e in entries) {
            val p = (states[e.spec.id] as? DownloadState.Active)?.progress ?: continue
            area.findViewWithTag<android.widget.TextView>("text-${e.spec.id}")?.text = progressText(p)
            area.findViewWithTag<ProgressBar>("bar-${e.spec.id}")?.progress = (p.done * 1000 / p.total).toInt()
        }
    }

    private fun row(entry: ModelEntry, state: DownloadState?) = card().apply {
        val status = app.files.status(entry)
        val local = entry.repo.isEmpty()
        addView(text(entry.title, Type.Title))
        addView(text("容量: ${bytesText(entry.bytes)}\n" + (if (local) "端末のファイルから取り込み（${entry.path}）" else "配布元: ${entry.repo}（Hugging Face）\nライセンス: ${entry.license.ifEmpty { "記載なし" }}") + if (entry.own) "\n${abilities(entry)}" else "", Type.Detail))
        val text = when {
            state is DownloadState.Active -> ""
            state is DownloadState.Waiting -> "回線を待っています"
            state is DownloadState.Failed -> describe(state.cause)
            status is FileStatus.Installed -> if (local) "取り込み済み" else "取得済み"
            status is FileStatus.Partial -> "途中まで取得済み（${bytesText(status.bytes)}）"
            app.borrowed(entry) -> "未取得（計測で転送したファイルを使えます）"
            local -> "ファイルが見つかりません。取り込み直してください"
            else -> "未取得"
        }
        val have = status is FileStatus.Installed
        addView(text(text, Type.Small).apply {
            tag = "text-${entry.spec.id}"; setTextColor(getColor(R.color.neutral)); setPadding(0, dp(6), 0, 0)
            val mark = if (state is DownloadState.Failed) Tone.Negative else if (have) Tone.Positive else null
            mark?.let { setCompoundDrawablesRelative(icon(it.icon, 20, it.color), null, null, null); compoundDrawablePadding = dp(8) }
        })
        if (state is DownloadState.Active) addView(progress().apply { tag = "bar-${entry.spec.id}" })
        val set = if (entry.own) button("設定", icon = R.drawable.ic_properties) { edit(entry) } else null
        val actions = when {
            state is DownloadState.Active || state is DownloadState.Waiting -> listOf(button("中止", icon = R.drawable.ic_stop) { app.downloads.stop(entry) })
            have -> listOfNotNull(set, button("削除", icon = R.drawable.ic_delete) { confirmDelete(entry) })
            local -> listOf(button("一覧から外す", icon = R.drawable.ic_delete) { confirmDelete(entry) })
            status is FileStatus.Partial -> listOf(button("続きから取得", Kind.Accent) { startModel(entry, "続きを取得しますか") }, button("途中の分を削除", Kind.Secondary) { confirmDelete(entry) })
            else -> listOfNotNull(button("取得", Kind.Accent) { startModel(entry, "取得しますか") }, if (entry.own) button("一覧から外す", icon = R.drawable.ic_delete) { confirmDelete(entry) } else null)
        }
        addView(flow(*actions.toTypedArray()))
    }

    private fun edit(e: ModelEntry) {
        val info = e.info ?: return
        val places = listOfNotNull(if (info.gpu) Compute.Gpu to "GPU" else null, if (info.cpu) Compute.Cpu to "CPU（遅いが、確実に動きやすい）" else null)
        val asks = listOfNotNull(TextEntry("名前", e.spec.label, max = ModelRegistry.MAX_LABEL, required = true), if (places.size > 1) ChoiceEntry("動かす場所", places.map { it.second }, places.indexOfFirst { it.first == e.spec.compute }) else null,
            if (ModelRegistry.usesTools(info) || (info.maxTokens ?: 4096) >= 4096) CheckEntry("メモ、予定、Web などのツールを使わせる", e.spec.tools) else null)
        form("モデルの設定", asks, about = "読み込めないときや答えが崩れるときは、動かす場所を変えてください。ツールを切ると、小さいモデルの受け答えが安定することがあります。") { v ->
            val tools = asks.indexOfFirst { it is CheckEntry }; val place = asks.indexOfFirst { it is ChoiceEntry }
            if (app.chat.state.value.busySince != null) return@form "返答の途中です。終わってから保存してください。"
            app.registry.change(e.spec.id, OwnSettings(v[0].trim(), if (place >= 0) places[v[place].toInt()].first else e.spec.compute, tools >= 0 && v[tools] == "true"))
            app.chat.renewModel(); null
        }
    }

    private fun confirmDelete(entry: ModelEntry) = confirm("${entry.title} を削除しますか", (if (entry.repo.isEmpty()) "使うには、もとのファイルをもう一度取り込む必要があります。" else "使うには、もう一度取得する必要があります。") + "会話とメモは消えません。", "削除") {
        app.scope.launch {
            val using = (app.models.state.value as? EngineState.Ready)?.spec?.fileName == entry.spec.fileName
            if (using && !app.chat.release()) return@launch toast("返答の途中です。終わってから削除してください。")
            runCatching { app.files.delete(entry) }.onSuccess {
                if (entry.own) {
                    app.downloads.set(entry, null); app.registry.remove(entry.spec.id)
                    if (app.chat.state.value.wanted.id == entry.spec.id) app.chat.choose(Models.Gemma12B, load = false)
                }
            }.onFailure { toast(it.message ?: "削除できませんでした。", Tone.Negative) }
            shown = emptyList()
            render(app.registry.entries.value, app.downloads.state.value)
        }
    }

    private companion object { const val FILE = 1; const val FOLDER = 2 }
}

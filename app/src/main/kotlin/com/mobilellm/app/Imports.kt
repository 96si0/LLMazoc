package com.mobilellm.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.mobilellm.core.EngineKind
import com.mobilellm.models.DownloadException
import com.mobilellm.models.Fit
import com.mobilellm.models.GgufFile
import com.mobilellm.models.ModelEntry
import com.mobilellm.models.ModelRegistry
import com.mobilellm.models.Progress
import com.mobilellm.models.UnusableModel
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 取り込もうとしている、端末のファイル。 */
data class Local(val uri: Uri, val name: String, val bytes: Long)

/** 端末のファイルからのモデルの取り込み。1つずつ行い、画面を閉じても続ける。 */
class Imports(private val app: HarnessApp) {
    /** [said] は、終わった後に見せる文。 */
    data class State(val name: String, val progress: Progress?, val said: String? = null, val tone: Tone = Tone.Informative) { val busy get() = said == null }

    val state = MutableStateFlow<State?>(null)
    private var job: Job? = null

    /** アプリが見えている間に呼ぶ。ほかの取り込みの途中なら false。 */
    fun start(file: Local): Boolean {
        if (job?.isCompleted == false) return false
        state.value = State(file.name, null)
        app.startForegroundService(Intent(app, ImportService::class.java))
        job = app.scope.launch {
            state.value = try {
                val known = app.registry.entries.value.map { it.sha256 }.toSet()
                val entry = take(file)
                app.chat.installed(entry.spec)
                State(file.name, null, if (entry.sha256 !in known) "「${entry.title}」を加えました。会話の画面の上のモデル名から選べます。" else "${entry.title} と同じファイルでした。取得済みとして使えます。", Tone.Positive)
            } catch (e: CancellationException) {
                state.value = null; throw e
            } catch (e: UnusableModel) {
                State(file.name, null, "取り込めません。${e.message}", Tone.Negative)
            } catch (e: DownloadException.NoSpace) {
                State(file.name, null, describe(e), Tone.Negative)
            } catch (e: Exception) {
                android.util.Log.w("Harness", "取り込みの失敗", e)
                State(file.name, null, "取り込めませんでした。もとのファイルを開けるか確かめて、もう一度試してください。", Tone.Negative)
            }
        }
        return true
    }

    private suspend fun take(file: Local): ModelEntry {
        if (Fit.of(file.bytes, app.memory) == Fit.TooBig) throw UnusableModel("この端末のメモリ（${bytesText(app.memory)}）に入らない大きさです（${bytesText(file.bytes)}）。")
        var shown = 0L
        val got = withContext(Dispatchers.IO) { app.contentResolver.openInputStream(file.uri) ?: throw IOException("開けない") }.use { source ->
            app.files.receive(source, file.bytes) { p ->
                val now = System.nanoTime()
                if (now - shown > 300_000_000) { shown = now; state.value = State(file.name, p) }
            }
        }
        return withContext(Dispatchers.IO) {
            try {
                val entry = app.registry.same(got.sha256) ?: app.registry.add(ModelRegistry.entry(file.name, got.bytes, got.sha256, got.info))
                app.files.adopt(got, entry)
                entry
            } finally { app.files.tidy() }
        }
    }

    fun stop() { job?.cancel() }

    /** 選んだファイルの名前と大きさ。 */
    suspend fun look(uri: Uri): Local = withContext(Dispatchers.IO) {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) Local(uri, c.getString(0) ?: "名前のないファイル", if (c.isNull(1)) 0 else c.getLong(1)) else null
        } ?: Local(uri, uri.lastPathSegment ?: "ファイル", 0)
    }

    /** フォルダーとその下から、モデルのファイルを探す。 */
    suspend fun search(tree: Uri): List<Local> = withContext(Dispatchers.IO) {
        val found = ArrayList<Local>(); val folders = ArrayDeque(listOf(DocumentsContract.getTreeDocumentId(tree))); var opened = 0
        while (folders.isNotEmpty() && opened++ < MAX_FOLDERS) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folders.removeFirst())
            app.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (c.getString(3) == DocumentsContract.Document.MIME_TYPE_DIR) folders += c.getString(0)
                    else if (name.endsWith(EngineKind.LiteRt.extension, ignoreCase = true) || GgufFile.standsAlone(name)) found += Local(DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)), name, c.getLong(2))
                }
            }
        }
        found.sortedBy { it.name.lowercase() }
    }

    private companion object { const val MAX_FOLDERS = 200 }
}

/** 取り込みの間だけ動かし、画面を離れても続ける。 */
class ImportService : Service() {
    private val app get() = application as HarnessApp
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private var watching = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { app.imports.stop(); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "モデルの取り込み", NotificationManager.IMPORTANCE_LOW))
        startForeground(ID, notification(null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (!watching) { watching = true; scope.launch { app.imports.state.collect { s -> if (s?.busy == true) manager.notify(ID, notification(s)) else { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } } } }
        return START_NOT_STICKY
    }

    /** OS が決めた時間の上限に達した。 */
    override fun onTimeout(startId: Int, fgsType: Int) { app.imports.stop(); stopSelf() }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun notification(s: Imports.State?): Notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_import)
        .setContentTitle("モデルを取り込み中").setContentText(s?.progress?.let(::progressText) ?: "準備中")
        .setProgress(1000, s?.progress?.let { (it.done * 1000 / it.total).toInt() } ?: 0, s?.progress == null).setOnlyAlertOnce(true).setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, ModelsActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .addAction(Notification.Action.Builder(null, "中止", PendingIntent.getService(this, 2, Intent(this, ImportService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)).build()).build()

    private companion object { const val CHANNEL = "import"; const val ID = 12; const val STOP = "stop" }
}

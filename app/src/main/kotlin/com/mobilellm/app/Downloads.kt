package com.mobilellm.app

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PersistableBundle
import com.mobilellm.models.DownloadException
import com.mobilellm.models.FileStatus
import com.mobilellm.models.ModelCatalog
import com.mobilellm.models.ModelEntry
import com.mobilellm.models.Progress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

sealed interface DownloadState {
    /** 回線や OS の都合で、始まるのを待っている。 */
    data object Waiting : DownloadState
    data class Active(val progress: Progress) : DownloadState
    data class Failed(val cause: Exception) : DownloadState
}

/** ダウンロードの予約と取り消し。進み具合は [state] に出る。実際の転送は [DownloadService] が行う。 */
class Downloads(private val app: HarnessApp) {
    val state = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    private val scheduler = app.getSystemService(JobScheduler::class.java)

    init {
        // アプリが終了しても、予約は OS に残っている
        val pending = scheduler.allPendingJobs.mapNotNull { app.registry.find(it.extras.getString(MODEL)) }
        state.value = pending.associate { it.spec.id to DownloadState.Waiting }
    }

    /** 従量制の回線につながっているか。モバイル回線で始める前の確認に使う。 */
    fun onMetered() = app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

    /** アプリが見えている間に呼ぶ。予約できなければ false。 */
    fun start(entry: ModelEntry, allowMetered: Boolean): Boolean {
        val network = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (!allowMetered) network.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val left = entry.bytes - ((app.files.status(entry) as? FileStatus.Partial)?.bytes ?: 0)
        val job = JobInfo.Builder(jobId(entry), ComponentName(app, DownloadService::class.java))
            .setUserInitiated(true)
            .setRequiredNetwork(network.build())
            .setEstimatedNetworkBytes(left, 0)
            .setExtras(PersistableBundle().apply { putString(MODEL, entry.spec.id) })
            .build()
        set(entry, DownloadState.Waiting)
        val ok = scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
        if (!ok) set(entry, DownloadState.Failed(DownloadException.Refused("OS が受け付けませんでした")))
        return ok
    }

    /** 書いた分は残すので、後で続きから取れる。 */
    fun stop(entry: ModelEntry) {
        scheduler.cancel(jobId(entry))
        set(entry, null)
    }

    fun set(entry: ModelEntry, value: DownloadState?) =
        state.update { if (value == null) it - entry.spec.id else it + (entry.spec.id to value) }

    /** アプリを開き直しても変わらない番号にする。 */
    private fun jobId(entry: ModelEntry) = if (entry.own) 1000 + entry.sha256.take(6).toInt(16) else 100 + ModelCatalog.entries.indexOf(entry)

    companion object { const val MODEL = "model" }
}

/** 利用者に見せる説明。 */
fun describe(e: Exception): String = when (e) {
    is DownloadException.NoSpace -> "空き容量が足りません。必要: ${bytesText(e.needed)}、今の空き: ${bytesText(e.free)}"
    is DownloadException.Corrupt -> "ファイルが壊れていたため消しました。もう一度取得してください。"
    is DownloadException.Locked -> "利用に配布元の許可が要ります。配布元のページで同意し、「API キー」の画面で Hugging Face のアクセストークンを入れてください。"
    is DownloadException.Interrupted -> "通信が途切れました。続きから再開できます。"
    else -> "取得できませんでした: ${e.message}"
}

package com.mobilellm.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import com.mobilellm.models.DownloadException
import com.mobilellm.models.ModelEntry
import com.mobilellm.models.Progress
import java.net.HttpURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** 利用者が始めたダウンロードを、OS の管理のもとで進める。画面を閉じても続く。 */
class DownloadService : JobService() {
    private val app get() = application as HarnessApp
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = HashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val entry = app.registry.find(params.extras.getString(Downloads.MODEL)) ?: return false
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "ダウンロード", NotificationManager.IMPORTANCE_LOW))
        setNotification(params, params.jobId, notification(entry, null), JOB_END_NOTIFICATION_POLICY_REMOVE)
        val network = params.network
        running[params.jobId] = scope.launch {
            var shown = 0L
            try {
                app.files.download(
                    entry,
                    connect = { url -> (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection },
                ) { p ->
                    val now = System.nanoTime()
                    if (now - shown > 500_000_000) {
                        shown = now
                        app.downloads.set(entry, DownloadState.Active(p))
                        setNotification(params, params.jobId, notification(entry, p), JOB_END_NOTIFICATION_POLICY_REMOVE)
                        if (p.phase == Progress.Phase.Downloading) updateTransferredNetworkBytes(params, p.done, 0)
                    }
                }
                app.downloads.set(entry, null)
                app.chat.installed(entry.spec)
                jobFinished(params, false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val again = (e as? DownloadException)?.retry == true
                app.downloads.set(entry, if (again) DownloadState.Waiting else DownloadState.Failed(e))
                jobFinished(params, again)
            } finally {
                running.remove(params.jobId)
            }
        }
        return true
    }

    /** 回線が切れたときや、OS が止めたとき。利用者が取り消したのでなければ、後で続きから取る。 */
    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        val entry = app.registry.find(params.extras.getString(Downloads.MODEL)) ?: return false
        val byUser = params.stopReason == JobParameters.STOP_REASON_CANCELLED_BY_APP || params.stopReason == JobParameters.STOP_REASON_USER
        app.downloads.set(entry, if (byUser) null else DownloadState.Waiting)
        return !byUser
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(entry: ModelEntry, p: Progress?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, ModelsActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("${entry.title} をダウンロード中")
            .setContentText(p?.let(::progressText) ?: "準備中")
            .setProgress(1000, p?.let { (it.done * 1000 / it.total).toInt() } ?: 0, p == null)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object { private const val CHANNEL = "download" }
}

fun progressText(p: Progress) =
    "${when (p.phase) { Progress.Phase.Verifying -> "照合中"; Progress.Phase.Copying -> "写しています"; else -> "取得中" }} ${bytesText(p.done)} / ${bytesText(p.total)}（${p.done * 100 / p.total}%）"

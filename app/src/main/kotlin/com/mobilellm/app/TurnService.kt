package com.mobilellm.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import com.mobilellm.core.Markdown
import com.mobilellm.core.TurnEnd
import com.mobilellm.core.TurnState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * 依頼を処理している間に動かし、画面を離れたり消したりしても続ける。常駐を選んでいれば、その後も通知を残し、そこから話しかけられるようにする。
 * 通知に会話の中身を出すのは、利用者がそう設定したときの返答だけ。
 */
class TurnService : Service() {
    private val app get() = application as HarnessApp
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private var watching = false
    private val manager by lazy { getSystemService(NotificationManager::class.java) }

    /** 画面が消えると、これを持たない限り処理が止まる。 */
    private val awake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mobilellm:turn").apply { setReferenceCounted(false) } }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> { app.chat.stop(); if (!watching) stopSelf(); return START_NOT_STICKY }
            LEAVE -> { app.settings.resident = false; if (!watching) stopSelf() else if (!working()) finish(); return START_NOT_STICKY }
        }
        manager.createNotificationChannel(NotificationChannel(WORK, "返答の処理", NotificationManager.IMPORTANCE_LOW))
        // 話しかける入口なので、埋もれないよう上に並べる。音と振動は付けない
        manager.createNotificationChannel(NotificationChannel(HOME, "常駐", NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null); enableVibration(false) })
        manager.createNotificationChannel(NotificationChannel(ALERT, "確認と返答の知らせ", NotificationManager.IMPORTANCE_HIGH))
        startForeground(ID_WORK, if (working()) working("準備しています") else standby(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (intent?.action == REPLY) RemoteInput.getResultsFromIntent(intent)?.getCharSequence(TEXT)?.toString()?.trim()?.take(MAX_TEXT)?.takeIf { it.isNotEmpty() }?.let {
            manager.cancel(ID_ALERT)
            app.chat.receive(it)
        }
        if (!watching) { watching = true; watch() }
        return START_NOT_STICKY
    }

    private fun working() = app.chat.state.value.answering

    private data class Seen(val busy: Boolean, val turn: TurnState?, val visible: Boolean)

    private fun watch() = scope.launch {
        var answering = false; var before: Long? = null
        combine(app.chat.state, app.visible) { s, visible -> Seen(s.answering, s.turn, visible) }.distinctUntilChanged().collect { (busy, turn, visible) ->
            if (busy) awake.acquire(LONGEST) else if (awake.isHeld) awake.release()
            val asking = when (turn) {
                is TurnState.AwaitingApproval -> "操作の許可を待っています"
                is TurnState.AwaitingPermission -> "続けるには、アプリを開いてください"
                else -> null
            }
            if (!busy) {
                if (visible) manager.cancel(ID_ALERT) else if (answering) { ended(before); app.releaseLater() }
                answering = false
                if (app.settings.resident) manager.notify(ID_WORK, standby()) else finish()
                return@collect
            }
            if (!answering) { answering = true; before = lastTurn() }
            manager.notify(ID_WORK, working(asking ?: when (turn) {
                TurnState.Generating -> "返答を書いています"
                is TurnState.Reviewing -> "答えを確かめています"
                is TurnState.RunningTool, TurnState.Checking -> "操作を処理しています"
                TurnState.Paused -> "端末を休ませています"
                else -> "準備しています"
            }))
            if (asking != null && !visible) alert(asking) else manager.cancel(ID_ALERT)
        }
    }

    private fun finish() { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }

    override fun onDestroy() {
        if (awake.isHeld) awake.release()
        scope.cancel()
        super.onDestroy()
    }

    private fun lastTurn() = app.chat.state.value.lines.lastOrNull { it.turn != null }?.turn?.id

    /** 背後で終わったことを知らせる。[before] は、始める前の最後の依頼。変わっていなければ、始まる前に失敗している。 */
    private fun ended(before: Long?) {
        val s = app.chat.state.value
        val end = if (lastTurn() == before) null else s.lines.lastOrNull { it.end != null }?.end
        val said = when (end) {
            is TurnEnd.Completed -> "返答が終わりました"
            is TurnEnd.Cancelled -> "返答を中断しました"
            else -> "返答できませんでした。アプリを開いて確かめてください"
        }
        val text = if (end is TurnEnd.Completed && app.settings.showReply && !s.temporary) Markdown.parse(end.text).text.trim().take(MAX_SHOWN) else ""
        val plain = base(ALERT, said).build()
        manager.notify(ID_ALERT, base(ALERT, text.ifEmpty { said }).setAutoCancel(true).addAction(reply("続けて話す")).apply {
            // 鍵の掛かった画面では、端末の設定に従って中身を隠す
            if (text.isNotEmpty()) { setStyle(Notification.BigTextStyle().bigText(text)); setVisibility(Notification.VISIBILITY_PRIVATE); setPublicVersion(plain) }
        }.build())
    }

    private fun alert(text: String) = manager.notify(ID_ALERT, base(ALERT, text).setAutoCancel(true).build())

    private fun working(text: String): Notification = base(WORK, text).setOngoing(true).addAction(act("中断", STOP, 1)).build()
    private fun standby(): Notification = base(HOME, "ここから話しかけられます").setOngoing(true).addAction(reply("話しかける")).addAction(act("常駐をやめる", LEAVE, 3)).build()

    private fun act(name: String, action: String, code: Int) = Notification.Action.Builder(null, name, PendingIntent.getService(this, code, Intent(this, TurnService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)).build()

    /** 入力した文を受け取るため、これだけは書き換えられる形にする。送り先はこのサービスに固定してある。 */
    private fun reply(name: String) = Notification.Action.Builder(null, name, PendingIntent.getForegroundService(this, 4, Intent(this, TurnService::class.java).setAction(REPLY), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        .addRemoteInput(RemoteInput.Builder(TEXT).setLabel("メッセージ").build()).setAuthenticationRequired(true).build()

    private fun base(channel: String, text: String) = Notification.Builder(this, channel)
        .setSmallIcon(R.drawable.ic_chat).setContentTitle(getString(R.string.app_name)).setContentText(text)
        .setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))

    companion object {
        private const val WORK = "work"
        private const val HOME = "home"
        private const val ALERT = "alert"
        private const val ID_WORK = 10
        const val ID_ALERT = 11
        private const val STOP = "stop"
        private const val LEAVE = "leave"
        private const val REPLY = "reply"
        private const val TEXT = "text"
        private const val MAX_TEXT = 4000
        private const val MAX_SHOWN = 1000

        /** 途中で異常が起きても、これより長くは端末を起こしておかない。 */
        private const val LONGEST = 40 * 60_000L
    }
}

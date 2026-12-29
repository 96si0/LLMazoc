package com.mobilellm.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings as SystemSettings
import android.view.View

/** 画面を離れた後の動き。 */
class BackgroundActivity : RowsActivity() {
    override val heading = "バックグラウンドの動作"

    override suspend fun rows(): List<View> {
        val s = app.settings
        val times = listOf(5 to "5分（標準）", 30 to "30分", 120 to "2時間", 0 to "下ろさない（メモリが足りなくなるまで）")
        val free = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        return listOf(
            text("画面を離れたり消したりしても、送った依頼の返答は最後まで続けます。終わると通知します。ダウンロードと取り込みも続きます。").apply { setPadding(0, 0, 0, dp(12)) },
            section("通知からの操作"),
            card(switch("常駐する", s.resident) { on -> s.resident = on; notify(on); if (on || app.chat.state.value.answering.not()) resident(on) },
                text("通知を出し続け、アプリを開かずにそこから話しかけられるようにします。続きは、最後に開いていた会話に加わります。予定の追加など確認の要る操作では、アプリを開いてください。", Type.Detail)),
            card(switch("返答の文章を通知に出す", s.showReply) { on -> s.showReply = on; notify(on) },
                text("切っている間は、終わったことだけを知らせます。入れると、通知を見た人に返答が読まれることがあります。「残さない」会話の文章は、いつも出しません。", Type.Detail)),
            section("モデルを載せておく時間", "画面を離れてから、この時間がたつとモデルをメモリから下ろします。長くすると次の返答が早く始まりますが、ほかのアプリが使えるメモリが減ります。下ろした後も、話しかければ読み込み直します。"),
            card(radios(times.map { it.second }, times.indexOfFirst { it.first == s.keepMinutes }) { s.keepMinutes = times[it].first }),
            section("電池の最適化"),
            card(text(if (free) "このアプリは、最適化の対象から外れています。" else "このアプリは、最適化の対象です。背後で止められることがあれば、対象から外してください。電池の減りは早くなります。", Type.Small),
                flow(button("端末の設定を開く", icon = R.drawable.ic_open_in, small = true) { try { startActivity(Intent(SystemSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (e: ActivityNotFoundException) { toast("端末の設定を開けませんでした。") } })))
    }

    private fun notify(on: Boolean) { if (on) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0) }
    private fun resident(on: Boolean) { val i = Intent(this, TurnService::class.java); if (on) startForegroundService(i) else stopService(i) }
}

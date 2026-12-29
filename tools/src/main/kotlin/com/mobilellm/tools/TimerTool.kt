package com.mobilellm.tools

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.provider.AlarmClock
import com.mobilellm.core.InitialTools
import com.mobilellm.core.Risk
import com.mobilellm.core.Tool
import com.mobilellm.core.ToolArgs
import com.mobilellm.core.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

/** 時計アプリにタイマーを頼む。他のアプリを開く操作なので、このアプリが見えている間だけ使える。 */
class TimerTool(private val context: Context, private val visible: () -> Boolean) : Tool {
    fun blockedReason(): String? = if (visible()) null else "アプリが画面に出ていないため、タイマーを開始できません。"

    override val spec = InitialTools.setTimer
    override fun risk(args: ToolArgs) = Risk.Confirm
    override fun preview(args: ToolArgs) = "${text(args.int("minutes"))}のタイマーを、時計アプリで開始します"

    override suspend fun execute(args: ToolArgs): ToolResult = withContext(Dispatchers.Main) {
        val minutes = args.int("minutes")
        try {
            context.startActivity(Intent(AlarmClock.ACTION_SET_TIMER)
                .setPackage(clock())
                .putExtra(AlarmClock.EXTRA_LENGTH, (minutes * 60).toInt())
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                .putExtra(AlarmClock.EXTRA_MESSAGE, "アシスタントのタイマー")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ToolResult.Ok(JsonPrimitive("時計アプリに${text(minutes)}のタイマーを頼みました。"))
        } catch (e: ActivityNotFoundException) {
            ToolResult.Fail("タイマーに対応した時計アプリがありません。")
        }
    }

    /** 時計アプリが複数あると選択画面が出るので、端末に最初から入っているものを名指しする。なければ選んでもらう。 */
    private fun clock(): String? = context.packageManager.queryIntentActivities(Intent(AlarmClock.ACTION_SET_TIMER), 0)
        .map { it.activityInfo }.firstOrNull { it.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 }?.packageName

    private fun text(m: Long) = listOfNotNull((m / 60).takeIf { it > 0 }?.let { "${it}時間" }, (m % 60).takeIf { it > 0 }?.let { "${it}分" }).joinToString("")
}

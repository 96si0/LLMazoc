package com.mobilellm.tools

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract.Calendars as C
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import com.mobilellm.core.InitialTools
import com.mobilellm.core.Risk
import com.mobilellm.core.Tool
import com.mobilellm.core.ToolArgs
import com.mobilellm.core.ToolResult
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

data class CalendarInfo(val id: Long, val name: String, val account: String, val primary: Boolean, val google: Boolean)

/**
 * 端末のカレンダーを使う2つのツール。既存の予定の変更と削除はしない。
 * [chosen] は書き込み先（null なら自動で決める）、[only] は読み取りを1つのカレンダーに限るときに使う。
 */
class CalendarTools(private val context: Context, private val chosen: () -> Long?, private val only: () -> Long? = { null }) {

    /** 使えない理由。使えるなら null。 */
    fun blockedReason(toolName: String): String? = when {
        PERMISSIONS.any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } -> "利用者がカレンダーの利用を許可していません。"
        toolName == InitialTools.addEvent.name && target() == null -> "書き込めるカレンダーが端末にありません。"
        else -> null
    }

    /** 書き込めるカレンダー。 */
    fun writable(): List<CalendarInfo> = query(C.CONTENT_URI, arrayOf(C._ID, C.CALENDAR_DISPLAY_NAME, C.ACCOUNT_NAME, C.IS_PRIMARY, C.ACCOUNT_TYPE),
        "${C.CALENDAR_ACCESS_LEVEL} >= ${C.CAL_ACCESS_CONTRIBUTOR} AND ${C.VISIBLE} = 1", null, C._ID) {
        CalendarInfo(it.getLong(0), it.getString(1).orEmpty(), it.getString(2).orEmpty(), it.getInt(3) == 1, it.getString(4) == "com.google")
    }

    /** 設定で選ばれていなければ、他の機器でも見られる、同期するカレンダーを優先する。 */
    fun target(): CalendarInfo? = writable().let { all ->
        all.firstOrNull { it.id == chosen() } ?: all.maxByOrNull { (if (it.google) 2 else 0) + (if (it.primary) 1 else 0) }
    }

    val list = object : Tool {
        override val spec = InitialTools.listEvents
        override fun risk(args: ToolArgs) = Risk.Auto
        override fun preview(args: ToolArgs) = "${args.date("from")} から ${args.date("to")} までの予定を見る"
        override suspend fun execute(args: ToolArgs): ToolResult = runInterruptible(Dispatchers.IO) {
            val all = events(args.date("from"), args.date("to"))
            var shown = all.size
            // 年を取り違えて過去を見ていることが多い。昔の予定を聞かれたのかもしれないので、断らずに伝える
            val past = InitialTools.pastDay(args.date("to"), LocalDate.now())?.let { listOf("注意: 過ぎた期間です。先の予定のことなら、${args.date("from").plusYears(1)} から調べ直してください。") }.orEmpty()
            fun result() = JsonArray((past + (all.take(shown) + if (shown < all.size) listOf("ほか${all.size - shown}件") else emptyList())).map(::JsonPrimitive))
            while (shown > 1 && result().toString().length > MAX_CHARS) shown--
            if (all.isEmpty()) return@runInterruptible ToolResult.Ok(JsonPrimitive((past + "${args.date("from")} から ${args.date("to")} までに予定はありません。").joinToString(" ")))
            ToolResult.Ok(result())
        }
    }

    val add = object : Tool {
        override val spec = InitialTools.addEvent
        override fun risk(args: ToolArgs) = Risk.Confirm
        override fun refuse(args: ToolArgs) = InitialTools.pastDay(args.date("date"), LocalDate.now())
        override fun preview(args: ToolArgs) =
            "予定を追加します\n${dayText(args.date("date"))} ${args.time("start")}〜${args.time("end")}\n「${args.text("title")}」\n追加先: ${target()?.name ?: "なし"}"

        override suspend fun execute(args: ToolArgs): ToolResult = runInterruptible(Dispatchers.IO) {
            val calendar = target() ?: return@runInterruptible ToolResult.Fail("書き込めるカレンダーがありません。")
            val zone = ZoneId.systemDefault()
            fun at(t: LocalTime) = args.date("date").atTime(t).atZone(zone).toInstant().toEpochMilli()
            val uri = context.contentResolver.insert(Events.CONTENT_URI, ContentValues().apply {
                put(Events.CALENDAR_ID, calendar.id)
                put(Events.TITLE, args.text("title"))
                put(Events.DTSTART, at(args.time("start")))
                put(Events.DTEND, at(args.time("end")))
                put(Events.EVENT_TIMEZONE, zone.id)
            }) ?: return@runInterruptible ToolResult.Fail("カレンダーが追加を受け付けませんでした。")
            // 頼んだとおりに入ったかを読み直して確かめる
            val saved = query(uri, arrayOf(Events.TITLE, Events.DTSTART), null, null, null) { it.getString(0) to it.getLong(1) }.firstOrNull()
            check(saved == args.text("title") to at(args.time("start"))) { "追加した予定を確認できない" }
            ToolResult.Ok(JsonPrimitive("「${args.text("title")}」を ${args.date("date")} ${args.time("start")}〜${args.time("end")} に追加しました。"))
        }
    }

    private fun events(from: LocalDate, to: LocalDate): List<String> {
        // 終日の予定は世界標準時で保存されている。日付の番号で探せば、時差で前後の日に混ざらない
        val uri = Instances.CONTENT_BY_DAY_URI.buildUpon().also {
            ContentUris.appendId(it, from.toEpochDay() + JULIAN); ContentUris.appendId(it, to.toEpochDay() + JULIAN)
        }.build()
        val limit = only()
        return query(uri, arrayOf(Instances.TITLE, Instances.ALL_DAY, Instances.BEGIN, Instances.END, Instances.START_DAY),
            if (limit == null) "${C.VISIBLE} = 1" else "${Instances.CALENDAR_ID} = $limit", null, "${Instances.START_DAY}, ${Instances.BEGIN}") {
            val title = it.getString(0).orEmpty().replace(Regex("\\s+"), " ").take(40).ifEmpty { "（名前なし）" }
            val day = LocalDate.ofEpochDay(it.getLong(4) - JULIAN)
            if (it.getInt(1) == 1) "$day 終日 $title" else "$day ${time(it.getLong(2))}〜${time(it.getLong(3))} $title"
        }
    }

    private fun time(millis: Long) = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(HOUR)

    private fun <T> query(uri: Uri, columns: Array<String>, where: String?, args: Array<String>?, order: String?, map: (Cursor) -> T): List<T> =
        context.contentResolver.query(uri, columns, where, args, order)?.use { c -> buildList { while (c.moveToNext()) add(map(c)) } }.orEmpty()

    companion object {
        val PERMISSIONS = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val NAMES = setOf(InitialTools.listEvents.name, InitialTools.addEvent.name)
        private const val JULIAN = 2440588L
        private const val MAX_CHARS = 400
        private val HOUR = DateTimeFormatter.ofPattern("HH:mm")
        private fun dayText(d: LocalDate) = "$d（${"月火水木金土日"[d.dayOfWeek.value - 1]}）"
    }
}

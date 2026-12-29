package com.mobilellm.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events

/** 利用者の予定に触れずに確かめるための、端末内だけのカレンダー。使い終わったら消す。 */
class TestCalendar(private val context: Context) {
    private val account = "harness-check"
    private fun Uri.asOwner() = buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, account).appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()

    fun create(): Long {
        delete()
        val uri = context.contentResolver.insert(Calendars.CONTENT_URI.asOwner(), ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, account); put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, account); put(Calendars.CALENDAR_DISPLAY_NAME, "試験用カレンダー")
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER); put(Calendars.OWNER_ACCOUNT, account)
            put(Calendars.VISIBLE, 1); put(Calendars.SYNC_EVENTS, 1); put(Calendars.CALENDAR_COLOR, 0xFF00897B.toInt())
            put(Calendars.CALENDAR_TIME_ZONE, java.time.ZoneId.systemDefault().id)
        })
        return checkNotNull(uri?.lastPathSegment?.toLong())
    }

    /** 試験用のカレンダーの予定だけを読む。 */
    fun events(id: Long): List<String> = context.contentResolver.query(Events.CONTENT_URI, arrayOf(Events.TITLE, Events.DTSTART, Events.DTEND),
        "${Events.CALENDAR_ID} = ? AND ${Events.DELETED} = 0", arrayOf("$id"), Events._ID)!!.use { c ->
        buildList { while (c.moveToNext()) add("${c.getString(0)} ${java.util.Date(c.getLong(1)).toInstant().atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()} ${(c.getLong(2) - c.getLong(1)) / 60000}分") }
    }

    fun addAllDay(id: Long, title: String, day: java.time.LocalDate) {
        context.contentResolver.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, id); put(Events.TITLE, title); put(Events.ALL_DAY, 1); put(Events.EVENT_TIMEZONE, "UTC")
            put(Events.DTSTART, day.toEpochDay() * 86_400_000); put(Events.DTEND, (day.toEpochDay() + 1) * 86_400_000)
        })
    }

    fun delete() = context.contentResolver.delete(Calendars.CONTENT_URI.asOwner(),
        "${Calendars.ACCOUNT_NAME} = ? AND ${Calendars.ACCOUNT_TYPE} = ?", arrayOf(account, CalendarContract.ACCOUNT_TYPE_LOCAL))

    fun left(): Int = context.contentResolver.query(Calendars.CONTENT_URI, arrayOf(Calendars._ID), "${Calendars.ACCOUNT_NAME} = ?", arrayOf(account), null)!!.use { it.count }
}

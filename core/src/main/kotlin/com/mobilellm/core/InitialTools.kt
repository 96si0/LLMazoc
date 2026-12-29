package com.mobilellm.core

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * 初版の5つのツールの仕様。説明には使いどころも書く。書かないと、小さいモデルは文章だけで答えることがある。
 * {next_monday} などは、モデルに渡すときに日付で置き換える。
 * 実際の操作は tools モジュールで実装する。
 */
object InitialTools {
    val searchNotes = ToolSpec(
        "search_notes", "保存済みのメモを探して中身を見る", Effect.Read,
        listOf(Param("query", ParamType.Text(100), "探す語。複数なら空白で区切る")),
    )
    val saveNote = ToolSpec(
        "save_note", "メモを保存する。メモや記録を頼まれたら必ず使う", Effect.Write,
        listOf(
            Param("title", ParamType.Text(100), "メモの題名"),
            Param("text", ParamType.Text(1000, multiLine = true), "メモの本文"),
        ),
    )
    val setTimer = ToolSpec(
        "set_timer", "タイマーを開始する。時間を計る、何分後に知らせる、という依頼に使う", Effect.Write,
        listOf(Param("minutes", ParamType.Integer(1, 1440), "分数")),
    )
    val listEvents = ToolSpec(
        "list_events", "カレンダーの予定を見る。予定や空きを聞かれたら必ず使う。来週は {next_monday} から {next_sunday} まで", Effect.Read,
        listOf(
            Param("from", ParamType.Date, "最初の日 YYYY-MM-DD"),
            Param("to", ParamType.Date, "最後の日 YYYY-MM-DD"),
        ),
    ) { a ->
        val days = ChronoUnit.DAYS.between(a.date("from"), a.date("to")) + 1
        when {
            days < 1 -> "to は from 以降の日にしてください。"
            days > 31 -> "期間は31日以内にしてください。"
            else -> null
        }
    }
    val addEvent = ToolSpec(
        "add_event", "カレンダーに予定を追加する", Effect.Write,
        listOf(
            Param("title", ParamType.Text(100), "予定の名前"),
            Param("date", ParamType.Date, "日付 YYYY-MM-DD。来年は {next_year} 年"),
            Param("start", ParamType.Time, "開始時刻 HH:MM"),
            Param("end", ParamType.Time, "終了時刻 HH:MM"),
        ),
    ) { a -> if (a.time("end") > a.time("start")) null else "end は start より後の時刻にしてください。" }

    /** 予定を追加する日が過ぎていれば、断る理由を返す。年を取り違えた呼び出しがほとんどなので、次に来る同じ月日も伝える。 */
    fun pastDay(day: LocalDate, today: LocalDate): String? {
        if (day >= today) return null
        val next = generateSequence(day) { it.plusYears(1) }.first { it >= today }
        return "$day は過ぎた日です。次の${day.monthValue}月${day.dayOfMonth}日は $next です。年を確かめて呼び直してください。"
    }

    val all = listOf(searchNotes, saveNote, setTimer, listEvents, addEvent)
}

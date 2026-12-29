package com.mobilellm.app

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.LineHeightSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import com.mobilellm.core.Markdown

/** 入力欄を並べた小窓。 */
sealed interface Entry { val name: String }
data class TextEntry(override val name: String, val value: String = "", val hint: String = "", val max: Int = 200, val lines: Int = 1, val number: Boolean = false, val required: Boolean = false, val secret: Boolean = false) : Entry
data class ChoiceEntry(override val name: String, val options: List<String>, val at: Int = 0) : Entry
data class CheckEntry(override val name: String, val on: Boolean = false) : Entry

/** 欄に入れた値を、並びのとおりに [save] へ渡す。[save] が文を返したら、それを理由として示し、閉じない。 */
fun Activity.form(title: String, entries: List<Entry>, yes: String = "保存", about: String? = null, save: (List<String>) -> String?) {
    val views = entries.map { e ->
        when (e) {
            is TextEntry -> field(e.value, e.hint, e.name, e.max).apply {
                inputType = if (e.secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else if (e.number) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                    else if (e.lines > 1) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE else InputType.TYPE_CLASS_TEXT
                if (e.lines > 1) { minLines = e.lines; maxLines = 10; gravity = Gravity.TOP }
            }
            is ChoiceEntry -> Picker(this, e.name, e.options, e.at)
            is CheckEntry -> checkbox(e.name, e.on)
        }
    }
    val problem = Alert(this, Tone.Negative).apply { say("") }
    val body = column().apply {
        about?.let { addView(text(it, Type.Small)) }
        entries.zip(views).forEach { (e, v) -> if (e !is CheckEntry) addView(text(e.name + if (e is TextEntry && e.required) "（必須）" else "", Type.Small).apply { setPadding(0, dp(12), 0, 0) }); addView(v) }
        addView(problem, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
    }
    dialog(title, content = body, yes = yes, firm = true) {
        val values = entries.zip(views).map { (e, v) -> when (e) { is TextEntry -> (v as EditText).text.toString(); is ChoiceEntry -> "${(v as Picker).at}"; is CheckEntry -> "${(v as CheckBox).isChecked}" } }
        val missing = entries.zip(values).firstOrNull { (e, v) -> e is TextEntry && e.required && v.isBlank() }?.first
        val why = missing?.let { "「${it.name}」を入れてください。" } ?: save(values)
        if (why != null) { problem.say(why); problem.post { problem.requestRectangleOnScreen(android.graphics.Rect(0, 0, problem.width, problem.height)) } }
        why == null
    }
}

/** 装飾記号を文字の太さや背景に、数式を組んだ形に直す。 */
fun Context.decorate(source: String): CharSequence {
    val m = Markdown.parse(source)
    if (m.spans.isEmpty()) return m.text
    return SpannableString(m.text).apply {
        for (s in m.spans) {
            fun set(vararg what: Any) = what.forEach { setSpan(it, s.start, s.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            when (s.style) {
                Markdown.Style.Bold -> set(StyleSpan(Typeface.BOLD))
                Markdown.Style.Italic -> set(StyleSpan(Typeface.ITALIC))
                Markdown.Style.Heading -> set(StyleSpan(Typeface.BOLD), RelativeSizeSpan(1.15f))
                Markdown.Style.Code -> set(TypefaceSpan(resources.getFont(R.font.source_code_pro)), BackgroundColorSpan(getColor(R.color.gray_100)), RelativeSizeSpan(0.88f))
                Markdown.Style.Block -> set(TypefaceSpan(resources.getFont(R.font.source_code_pro)), RelativeSizeSpan(0.88f), LeadingMarginSpan.Standard(dp(12)), Panel(getColor(R.color.layer_1), dp(8).toFloat(), dp(8), s.start, s.end))
                Markdown.Style.Quote -> set(QuoteSpan(getColor(R.color.gray_400), dp(3), dp(12)))
                Markdown.Style.Strike -> set(StrikethroughSpan())
                // 描けない式は、書かれたままにする
                Markdown.Style.Math -> formulaSpan(s.latex, s.wide)?.let { set(it) }
            }
        }
    }
}

/** コードのまとまりの地。最初と最後の行だけ、角を丸める。 */
private class Panel(private val color: Int, private val radius: Float, private val pad: Int, private val from: Int, private val to: Int) : LineBackgroundSpan, LineHeightSpan {
    override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt) {
        if (start <= from) { fm.ascent -= pad; fm.top -= pad }
        if (end >= to) { fm.descent += pad; fm.bottom += pad }
    }

    override fun drawBackground(c: Canvas, p: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, line: Int) {
        val old = p.color; p.color = color
        val t = if (start <= from) top.toFloat() else top - radius; val b = if (end >= to) bottom.toFloat() else bottom + radius
        c.save(); c.clipRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()); c.drawRoundRect(left.toFloat(), t, right.toFloat(), b, radius, radius, p); c.restore()
        p.color = old
    }
}

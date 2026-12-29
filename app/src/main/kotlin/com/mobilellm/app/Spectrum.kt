package com.mobilellm.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputFilter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

/*
 * Adobe Spectrum 2 の見た目を、Android の標準の部品で組み立てる。
 * 色は res/values と res/values-night の colors.xml（design tokens から生成）、寸法と文字の大きさは、同じ tokens の携帯（mobile）向けと日中韓（cjk）向けの値。
 * 書体の Adobe Clean Han は配布されていないので、端末の標準の書体を使う。
 */

private const val S_ENABLED = android.R.attr.state_enabled
private const val S_PRESSED = android.R.attr.state_pressed
private const val S_FOCUSED = android.R.attr.state_focused
private const val S_CHECKED = android.R.attr.state_checked
private const val S_ACTIVATED = android.R.attr.state_activated

/** 文字の役割。大きさは sp、行の高さは大きさに対する比、太さは 400 が標準。 */
enum class Type(val size: Float, val line: Float, val weight: Int, val color: Int = R.color.neutral) {
    /** 画面の題。heading-cjk-size-s */
    Heading(22f, 1.5f, 800),
    /** 画面の中の区切り。title-cjk-size-l */
    Section(19f, 1.5f, 700),
    /** 項目の名前。title-cjk-size-m */
    Title(17f, 1.5f, 700),
    /** 読む文章。body-cjk-size-m */
    Body(17f, 1.7f, 400),
    /** 補足の文章。body-cjk-size-s */
    Small(15f, 1.6f, 400, R.color.subdued),
    /** 説明や日時。body-cjk-size-xs */
    Detail(13f, 1.6f, 400, R.color.subdued),
}

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
private fun Context.dpf(v: Float) = v * resources.displayMetrics.density
fun Context.paint(id: Int) = getColor(id)
fun weight(w: Int): Typeface = Typeface.create(Typeface.DEFAULT, w, false)

/** 押した、選んだ、使えない、の順に当てはめる色。 */
private fun Context.states(normal: Int, pressed: Int = normal, disabled: Int = R.color.disabled, checked: Int = normal) = ColorStateList(
    arrayOf(intArrayOf(-S_ENABLED), intArrayOf(S_CHECKED), intArrayOf(S_PRESSED), intArrayOf()),
    intArrayOf(getColor(disabled), getColor(checked), getColor(pressed), getColor(normal)))

/** 角を丸めた面。[color] と [border] は色の資源で、0なら塗らない。 */
fun Context.surface(color: Int, radius: Int, border: Int = 0, width: Int = 2) = GradientDrawable().apply {
    if (color != 0) setColor(getColor(color))
    cornerRadius = dpf(radius.toFloat())
    if (border != 0) setStroke(dp(width), getColor(border))
}

fun Context.icon(id: Int, size: Int = 20, color: ColorStateList = ColorStateList.valueOf(getColor(R.color.neutral))): Drawable =
    getDrawable(id)!!.mutate().apply { setTintList(color); setBounds(0, 0, dp(size), dp(size)) }
fun Context.icon(id: Int, size: Int, color: Int) = icon(id, size, ColorStateList.valueOf(getColor(color)))

fun TextView.type(t: Type) = apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, t.size)
    typeface = weight(t.weight)
    setTextColor(context.getColor(t.color))
    setLineHeight(TypedValue.COMPLEX_UNIT_SP, t.size * t.line)
}

fun Context.text(s: CharSequence, t: Type = Type.Small) = TextView(this).apply { type(t); text = s; if (t == Type.Heading || t == Type.Section) isAccessibilityHeading = true }

// ---- ボタン ----

/** 目立たせ方。1つの場所で [Accent] は1つだけにする。 */
enum class Kind(val fill: Int, val down: Int, val ink: Int, val shape: Boolean = true) {
    Accent(R.color.accent, R.color.accent_down, android.R.color.white),
    Negative(R.color.negative, R.color.negative_down, android.R.color.white),
    Secondary(R.color.gray_100, R.color.gray_200, R.color.neutral),
    /** 並べて置く、その場の操作。角の丸い四角 */
    Action(R.color.gray_100, R.color.gray_200, R.color.neutral, false),
    /** 地を塗らない操作 */
    Quiet(0, R.color.gray_100, R.color.neutral, false),
}

private fun Context.fill(k: Kind, radius: Int, inset: Int = 0): Drawable {
    fun face(color: Int) = surface(color, radius).let { if (inset == 0) it else android.graphics.drawable.InsetDrawable(it, 0, dp(inset), 0, dp(inset)) }
    return StateListDrawable().apply {
        addState(intArrayOf(-S_ENABLED), face(if (k == Kind.Quiet) 0 else R.color.disabled_background))
        addState(intArrayOf(S_CHECKED), face(R.color.neutral))
        addState(intArrayOf(S_PRESSED), face(k.down))
        // キーボードで選んでいるとき
        addState(intArrayOf(S_FOCUSED), surface(k.fill, radius, R.color.focus))
        addState(intArrayOf(), face(k.fill))
        setExitFadeDuration(130)
    }
}

/** 高さ40dp（M）のボタン。[small] は、見た目を30dp（S）にして、押せる範囲だけ40dpに保つ。 */
fun Context.button(name: String, kind: Kind = Kind.Action, icon: Int = 0, small: Boolean = false, onClick: (View) -> Unit): Button = Button(this, null, 0).apply {
    dress(kind, small); if (icon != 0) mark(icon, small)
    text = name; isClickable = true; isFocusable = true
    setOnClickListener(onClick)
}

private fun TextView.dress(kind: Kind, small: Boolean) {
    val ink = context.states(kind.ink, checked = R.color.gray_25)
    background = context.fill(kind, if (kind.shape) 20 else if (small) 7 else 8, if (small) 5 else 0)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, if (small) 15f else 17f)
    typeface = weight(if (kind.shape) 700 else 500)
    setTextColor(ink)
    isAllCaps = false; gravity = Gravity.CENTER; includeFontPadding = false; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
    minHeight = context.dp(40); minimumHeight = context.dp(40); minWidth = context.dp(if (kind.shape) 90 else 40); minimumWidth = minWidth
    val side = context.dp(if (small) 11 else if (kind.shape) 20 else 15)
    setPaddingRelative(side, 0, side, 0)
}

/** 文字の前にアイコンを置く。 */
fun TextView.mark(id: Int, small: Boolean = false, end: Int = 0) {
    val size = if (small) 18 else 20
    setCompoundDrawablesRelative(if (id == 0) null else context.icon(id, size, textColors), null, if (end == 0) null else context.icon(end, size, textColors), null)
    compoundDrawablePadding = context.dp(if (small) 6 else 8)
    if (id != 0) setPaddingRelative(context.dp(if (small) 9 else 12), 0, paddingEnd, 0)
    if (end != 0) setPaddingRelative(paddingStart, 0, context.dp(if (small) 7 else 11), 0)
}

/** アイコンだけのボタン。[name] は読み上げと、長押しの説明に使う。 */
fun Context.iconButton(id: Int, name: String, kind: Kind = Kind.Quiet, size: Int = 40, onClick: (View) -> Unit) = ImageButton(this, null, 0).apply {
    background = fill(kind, if (kind.shape) size / 2 else 8)
    scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
    val pad = dp((size - 20) / 2); setPadding(pad, pad, pad, pad)
    imageTintList = states(kind.ink)
    setImageResource(id); name(name)
    isClickable = true; isFocusable = true; setOnClickListener(onClick)
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
}

fun View.name(n: String) { contentDescription = n; tooltipText = n }

/** 押すたびに入と切が変わるボタン。 */
fun Context.toggle(name: String, icon: Int, onClick: (CompoundButton) -> Unit): CheckBox = CheckBox(this, null, 0).apply {
    buttonDrawable = null; dress(Kind.Action, true); text = name; mark(icon, true)
    isClickable = true; isFocusable = true; setOnClickListener { onClick(this) }
}

/** 横に並べて1つだけ選ぶボタン。選んでいるものは地の色が変わる。選んであるものを押したときも [choose] を呼ぶ。 */
fun Context.segments(name: String, options: List<String>, at: Int, choose: (Int) -> Unit) = RadioGroup(this).apply {
    orientation = LinearLayout.HORIZONTAL; contentDescription = name
    options.forEachIndexed { i, o -> addView(RadioButton(context, null, 0).apply {
        buttonDrawable = null; dress(Kind.Action, true); text = o; id = i + 1; isChecked = i == at
        isClickable = true; isFocusable = true; setOnClickListener { choose(i) }
    }, RadioGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { if (i > 0) marginStart = dp(8) }) }
}

// ---- 入と切、選択 ----

private enum class Shape { Switch, Box, Dot }

/** スイッチ、チェック、ラジオの印。 */
private class Mark(private val c: Context, private val shape: Shape) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val u = c.resources.displayMetrics.density
    private val w = when (shape) { Shape.Switch -> 34f; Shape.Box -> 20f; Shape.Dot -> 18f } * u
    private val h = (if (shape == Shape.Dot) 18f else 20f) * u
    override fun getIntrinsicWidth() = w.roundToInt()
    override fun getIntrinsicHeight() = h.roundToInt()
    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean { invalidateSelf(); return true }
    override fun draw(canvas: Canvas) {
        val on = S_CHECKED in state; val enabled = S_ENABLED in state
        val line = c.getColor(if (enabled) (if (S_PRESSED in state) R.color.gray_900 else R.color.gray_800) else R.color.gray_400)
        val inside = c.getColor(R.color.gray_25)
        val x = bounds.left.toFloat(); val y = bounds.exactCenterY() - h / 2
        fun box(inset: Float, radius: Float, color: Int, stroke: Float = 0f) {
            paint.style = if (stroke > 0) Paint.Style.STROKE else Paint.Style.FILL; paint.strokeWidth = stroke; paint.color = color
            val i = inset + stroke / 2; canvas.drawRoundRect(RectF(x + i, y + i, x + w - i, y + h - i), radius - i, radius - i, paint)
        }
        fun dot(cx: Float, r: Float, color: Int) { paint.style = Paint.Style.FILL; paint.color = color; canvas.drawCircle(cx, y + h / 2, r, paint) }
        when (shape) {
            Shape.Switch -> {
                if (on) box(0f, h / 2, line) else { box(0f, h / 2, inside); box(0f, h / 2, line, 2 * u) }
                dot(if (on) x + w - h / 2 else x + h / 2, (if (on) 7f else 6f) * u, if (on) inside else line)
            }
            Shape.Box -> if (!on) { box(0f, 4 * u, inside); box(0f, 4 * u, line, 2 * u) } else {
                box(0f, 4 * u, line)
                paint.style = Paint.Style.STROKE; paint.strokeWidth = 2 * u; paint.color = inside; paint.strokeCap = Paint.Cap.ROUND; paint.strokeJoin = Paint.Join.ROUND
                canvas.drawPath(Path().apply { moveTo(x + 5.5f * u, y + 10.5f * u); lineTo(x + 8.7f * u, y + 13.7f * u); lineTo(x + 14.5f * u, y + 6.5f * u) }, paint)
            }
            Shape.Dot -> { dot(x + w / 2, w / 2, line); dot(x + w / 2, w / 2 - (if (on) 6f else 2f) * u, inside) }
        }
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

private fun <T : CompoundButton> T.dress(shape: Shape, name: String): T = apply {
    buttonDrawable = Mark(context, shape); background = null; text = name
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); setTextColor(context.states(R.color.neutral)); typeface = weight(400)
    gravity = Gravity.CENTER_VERTICAL; minHeight = context.dp(44); minimumHeight = context.dp(44)
    setPaddingRelative(context.dp(10), context.dp(6), 0, context.dp(6)); isClickable = true; isFocusable = true
    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
}

fun Context.switch(name: String, on: Boolean, change: (Boolean) -> Unit): CompoundButton = object : CheckBox(this, null, 0) {
    override fun getAccessibilityClassName(): CharSequence = android.widget.Switch::class.java.name
}.dress(Shape.Switch, name).apply { isChecked = on; setOnCheckedChangeListener { _, v -> change(v) } }

fun Context.checkbox(name: String, on: Boolean): CheckBox = CheckBox(this, null, 0).dress(Shape.Box, name).apply { isChecked = on }

/** 1つだけ選ぶ並び。 */
fun Context.radios(options: List<String>, at: Int, choose: (Int) -> Unit) = RadioGroup(this).apply {
    options.forEachIndexed { i, name -> addView(RadioButton(context, null, 0).dress(Shape.Dot, name).apply { id = i + 1; isChecked = i == at; setOnClickListener { choose(i) } }, RadioGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
}

// ---- 入力 ----

/** 枠のある入力欄の地。中に入力があるときは、枠を濃くする。 */
fun Context.fieldFace(radius: Int = 8): Drawable = StateListDrawable().apply {
    addState(intArrayOf(S_FOCUSED), surface(R.color.gray_25, radius, R.color.gray_900))
    addState(intArrayOf(S_ACTIVATED), surface(R.color.gray_25, radius, R.color.gray_900))
    addState(intArrayOf(), surface(R.color.gray_25, radius, R.color.gray_300))
}

fun Context.field(value: String = "", hint: String = "", name: String = hint, max: Int = 0) = EditText(this).apply {
    background = fieldFace(); this.hint = hint; contentDescription = name
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); setTextColor(getColor(R.color.neutral)); setHintTextColor(getColor(R.color.subdued))
    setPaddingRelative(dp(15), dp(9), dp(15), dp(9)); minHeight = dp(44)
    if (max > 0) filters = arrayOf(InputFilter.LengthFilter(max))
    setText(value)
    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) }
}

/** 押すと下から選択肢が出る欄。選んだ番号を [at] に持つ。 */
class Picker(context: Context, private val name: String, private val options: List<String>, start: Int, choose: (Int) -> Unit = {}) : TextView(context) {
    var at = start.coerceIn(0, maxOf(0, options.lastIndex)); private set
    init {
        background = context.fieldFace(); type(Type.Body); setLineHeight(TypedValue.COMPLEX_UNIT_SP, 22f)
        minHeight = context.dp(44); gravity = Gravity.CENTER_VERTICAL; setPaddingRelative(context.dp(15), context.dp(9), 0, context.dp(9))
        mark(0, end = R.drawable.ic_chevron_down); isClickable = true; isFocusable = true
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) }
        show()
        setOnClickListener { context.tray(name, options.mapIndexed { i, o -> Item(o, selected = i == at) { at = i; show(); choose(i) } }) }
    }
    private fun show() { text = options.getOrElse(at) { "" }; contentDescription = "$name、$text" }
    override fun getAccessibilityClassName(): CharSequence = android.widget.Spinner::class.java.name
}

private fun Context.rail(height: Int, fill: Int) = LayerDrawable(arrayOf(surface(R.color.gray_300, height), ClipDrawable(surface(fill, height), Gravity.START, ClipDrawable.HORIZONTAL))).apply {
    setId(0, android.R.id.background); setId(1, android.R.id.progress)
    for (i in 0..1) { setLayerHeight(i, dp(height)); setLayerGravity(i, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL) }
}

fun Context.slider(range: IntRange, value: Int, change: (Int, Boolean) -> Unit) = SeekBar(this).apply {
    progressDrawable = rail(4, R.color.gray_700); progressTintList = null; progressBackgroundTintList = null; splitTrack = false; background = null
    thumb = surface(R.color.gray_25, 10, R.color.gray_800).apply { setSize(dp(20), dp(20)) }; thumbTintList = null; thumbOffset = 0
    min = range.first; max = range.last; progress = value
    minimumHeight = dp(40); setPaddingRelative(0, dp(10), 0, dp(10))
    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(40))
    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar, v: Int, byUser: Boolean) = change(v, byUser)
        override fun onStartTrackingTouch(bar: SeekBar) {}
        override fun onStopTrackingTouch(bar: SeekBar) {}
    })
}

fun Context.progress() = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
    progressDrawable = rail(8, R.color.accent); progressTintList = null; progressBackgroundTintList = null; isIndeterminate = false; max = 1000
    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(8)).apply { topMargin = dp(8); bottomMargin = dp(12) }
}

// ---- まとまり ----

fun Context.column(vararg views: View, gap: Int = 0) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    views.forEachIndexed { i, v -> addView(v, (v.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)).apply { if (i > 0) topMargin += dp(gap) }) }
}

/** 関係するものを1つの面にまとめる。 */
fun Context.card(vararg views: View) = column(*views).apply {
    background = surface(R.color.layer_1, 10); setPadding(dp(16), dp(14), dp(16), dp(14))
    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
}

/** 別の画面へ進む行。 */
fun Context.link(icon: Int, name: String, about: String, onClick: () -> Unit) = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(14), dp(12), dp(14)); isClickable = true; isFocusable = true
    background = StateListDrawable().apply { addState(intArrayOf(S_PRESSED), surface(R.color.gray_100, 10)); addState(intArrayOf(S_FOCUSED), surface(R.color.layer_1, 10, R.color.focus)); addState(intArrayOf(), surface(R.color.layer_1, 10)) }
    addView(picture(icon, 24)); addView(column(text(name, Type.Title), text(about, Type.Detail)), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12); marginEnd = dp(8) }); addView(picture(R.drawable.ic_chevron_right, 20, R.color.subdued))
    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
    setOnClickListener { onClick() }
}

fun Context.picture(id: Int, size: Int = 20, color: Int = R.color.neutral) = android.widget.ImageView(this).apply {
    setImageResource(id); imageTintList = ColorStateList.valueOf(getColor(color)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
}

enum class Tone(val color: Int, val icon: Int) {
    Notice(R.color.notice_visual, R.drawable.ic_alert_triangle), Negative(R.color.negative_visual, R.drawable.ic_alert_triangle),
    Informative(R.color.informative_visual, R.drawable.ic_info_circle), Positive(R.color.positive_visual, R.drawable.ic_checkmark_circle)
}

/** その場に出す知らせ。中の文は [say] で変える。 */
class Alert(context: Context, private var tone: Tone = Tone.Informative) : TextView(context) {
    init { type(Type.Small); setTextColor(context.getColor(R.color.neutral)); setPaddingRelative(context.dp(14), context.dp(10), context.dp(14), context.dp(10)); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE; look() }
    private fun look() { background = context.surface(R.color.gray_25, 10, tone.color); setCompoundDrawablesRelative(context.icon(tone.icon, 20, tone.color), null, null, null); compoundDrawablePadding = context.dp(10) }
    fun say(s: String, t: Tone = tone) { if (t != tone) { tone = t; look() }; if (text.toString() != s) text = s; visibility = if (s.isEmpty()) View.GONE else View.VISIBLE }
}

/** 入りきらなければ折り返す並び。[end] なら右へ寄せる。 */
class Flow(context: Context, private val gap: Int = 8, private val end: Boolean = false) : ViewGroup(context) {
    private val space = context.dp(gap)
    private fun rows(width: Int): List<List<View>> {
        val rows = ArrayList<MutableList<View>>(); var used = 0
        for (v in (0 until childCount).map(::getChildAt)) {
            if (v.visibility == GONE) continue
            if (rows.isEmpty() || used + space + v.measuredWidth > width) { rows += mutableListOf(v); used = v.measuredWidth } else { rows.last() += v; used += space + v.measuredWidth }
        }
        return rows
    }
    override fun onMeasure(w: Int, h: Int) {
        val width = if (MeasureSpec.getMode(w) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE / 2 else MeasureSpec.getSize(w) - paddingLeft - paddingRight
        for (i in 0 until childCount) getChildAt(i).let { it.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), it.layoutParams.height.let { x -> if (x > 0) MeasureSpec.makeMeasureSpec(x, MeasureSpec.EXACTLY) else MeasureSpec.UNSPECIFIED }) }
        val rows = rows(width)
        val wide = rows.maxOfOrNull { r -> r.sumOf { it.measuredWidth } + space * (r.size - 1) } ?: 0
        val tall = rows.sumOf { r -> r.maxOf { it.measuredHeight } } + space * maxOf(0, rows.size - 1)
        setMeasuredDimension(resolveSize(wide + paddingLeft + paddingRight, w), resolveSize(tall + paddingTop + paddingBottom, h))
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val inner = width - paddingLeft - paddingRight; var y = paddingTop
        for (row in rows(inner)) {
            val high = row.maxOf { it.measuredHeight }
            var x = paddingLeft + if (end) inner - row.sumOf { it.measuredWidth } - space * (row.size - 1) else 0
            for (v in row) { val top = y + (high - v.measuredHeight) / 2; v.layout(x, top, x + v.measuredWidth, top + v.measuredHeight); x += v.measuredWidth + space }
            y += high + space
        }
    }
    override fun generateDefaultLayoutParams() = LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
}

fun Context.flow(vararg views: View, gap: Int = 8, end: Boolean = false) = Flow(this, gap, end).apply {
    views.forEach(::addView); layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
}

/** 押すと外せる札。 */
fun Context.tag(name: String, icon: Int, about: String, remove: (() -> Unit)?) = TextView(this).apply {
    dress(Kind.Action, true); text = name; mark(icon, true, if (remove == null) 0 else R.drawable.ic_close); contentDescription = about
    if (remove != null) { isClickable = true; isFocusable = true; setOnClickListener { remove() } }
}

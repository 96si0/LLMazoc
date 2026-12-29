package com.mobilellm.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** 画面の端の余白を、切り欠きやキーボードに合わせる。 */
fun Activity.setPaddedContent(root: View) {
    root.setOnApplyWindowInsetsListener { v, insets ->
        val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
        v.setPadding(b.left, b.top, b.right, b.bottom)
        WindowInsets.CONSUMED
    }
    setContentView(root)
}

private tailrec fun Context.activity(): Activity? = this as? Activity ?: (this as? ContextWrapper)?.baseContext?.activity()

/** 小窓。[content] は文章の下に置く。[yes] を押して [act] が false を返したら、閉じない。 */
fun Activity.dialog(title: String, message: CharSequence? = null, content: View? = null, yes: String? = null, no: String? = "やめる", kind: Kind = Kind.Accent, other: Pair<String, () -> Unit>? = null, firm: Boolean = false, act: () -> Boolean = { true }): Dialog {
    val d = Dialog(this, R.style.Window)
    val body = column().apply {
        setPadding(dp(24), dp(4), dp(24), dp(4))
        message?.let { addView(text(it, Type.Body)) }
        content?.let { addView(it) }
    }
    val buttons = flow(end = true).apply {
        setPadding(dp(24), dp(12), dp(24), dp(24))
        no?.let { n -> addView(button(n, Kind.Secondary) { d.dismiss() }) }
        other?.let { (n, run) -> addView(button(n, Kind.Secondary) { d.dismiss(); run() }) }
        yes?.let { n -> addView(button(n, kind) { if (act()) d.dismiss() }) }
    }
    d.setContentView(LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = surface(R.color.elevated, 16, R.color.popover_border, 1); clipToOutline = true
        addView(text(title, Type.Section).apply { setPadding(dp(24), dp(22), dp(24), dp(8)) })
        addView(ScrollView(context).apply { addView(body) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        addView(buttons)
    })
    // 書きかけの文が、外側に触れただけで消えないようにする
    d.setCanceledOnTouchOutside(!firm)
    d.window!!.setLayout(minOf(resources.displayMetrics.widthPixels - dp(32), dp(480)), WRAP_CONTENT)
    if (!isFinishing) d.show()
    return d
}

/** 並びの中の1つ。 */
class Item(val name: String, val icon: Int = 0, val about: String = "", val selected: Boolean = false, val enabled: Boolean = true, val danger: Boolean = false, val act: () -> Unit)

private fun Context.rowFace(selected: Boolean = false): Drawable = StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_pressed), surface(R.color.menu_down, 8)); addState(intArrayOf(android.R.attr.state_focused), surface(0, 8, R.color.focus))
    addState(intArrayOf(), surface(if (selected) R.color.gray_100 else 0, 8))
}

fun Context.menuRow(i: Item, close: () -> Unit) = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(48); setPadding(dp(12), dp(7), dp(12), dp(7)); background = rowFace()
    val ink = if (!i.enabled) R.color.disabled else if (i.danger) R.color.negative_text else R.color.neutral
    if (i.icon != 0) addView(picture(i.icon, 20, ink).apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(12) })
    addView(column().apply {
        addView(text(i.name, Type.Body).apply { setLineHeight(android.util.TypedValue.COMPLEX_UNIT_SP, 23f); setTextColor(getColor(ink)); isEnabled = i.enabled })
        if (i.about.isNotEmpty()) addView(text(i.about, Type.Detail))
    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    if (i.selected) { addView(picture(R.drawable.ic_checkmark, 20, R.color.accent_text)); stateDescription = "選択中" }
    isEnabled = i.enabled; isClickable = i.enabled; isFocusable = true
    if (i.enabled) setOnClickListener { close(); i.act() }
}

/** 下から出る一覧。携帯では、メニューや選択肢をここに出す。 */
fun Context.tray(title: String?, items: List<Item>) {
    val a = activity() ?: return
    val d = Dialog(a, R.style.Window_Tray)
    val list = column().apply { setPadding(dp(8), 0, dp(8), dp(8)); items.forEach { addView(menuRow(it, d::dismiss)) } }
    val root = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        val r = 16 * resources.displayMetrics.density
        background = GradientDrawable().apply { setColor(getColor(R.color.elevated)); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
        addView(View(a).apply { background = surface(R.color.gray_400, 2) }, LinearLayout.LayoutParams(dp(32), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8); bottomMargin = dp(6) })
        title?.let { addView(text(it, Type.Title).apply { setPadding(dp(20), dp(6), dp(20), dp(6)); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; isAccessibilityHeading = true }) }
        addView(ScrollView(a).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
    }
    d.edge(root, Gravity.BOTTOM, MATCH_PARENT, WRAP_CONTENT)
}

/** 横から出る案内。 */
fun Activity.side(content: (Dialog) -> View) {
    val d = Dialog(this, R.style.Window_Side)
    d.edge(FrameLayout(this).apply { setBackgroundColor(getColor(R.color.elevated)); addView(content(d)) }, Gravity.START, minOf(dp(304), resources.displayMetrics.widthPixels - dp(56)), MATCH_PARENT)
}

private fun Dialog.edge(root: View, at: Int, w: Int, h: Int) {
    root.setOnApplyWindowInsetsListener { v, insets ->
        val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        v.setPadding(0, if (at == Gravity.BOTTOM) 0 else b.top, 0, b.bottom)
        WindowInsets.CONSUMED
    }
    setContentView(root)
    window!!.run {
        attributes = attributes.apply { gravity = at; setFitInsetsTypes(0); layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        addFlags(android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
        setLayout(w, h); setDecorFitsSystemWindows(false)
    }
    setCanceledOnTouchOutside(true)
    show()
}

/** 選択肢から1つ選ぶ。 */
fun Activity.pick(title: String, options: List<String>, at: Int = -1, icons: List<Int> = emptyList(), chosen: (Int) -> Unit) =
    tray(title, options.mapIndexed { i, o -> Item(o, icons.getOrElse(i) { 0 }, selected = i == at, danger = o.startsWith("削除") || o.endsWith("を消す")) { chosen(i) } })

private val main = Handler(Looper.getMainLooper())

/** 下に少しの間だけ出す知らせ。押すと消える。 */
fun Activity.toast(message: String, tone: Tone? = null) {
    val host = window.decorView as FrameLayout
    host.findViewWithTag<View>("toast")?.let(host::removeView)
    val bottom = host.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())?.bottom ?: 0
    val v = TextView(this).apply {
        tag = "toast"; type(Type.Small); setTextColor(getColor(android.R.color.white)); text = message
        background = surface(when (tone) { Tone.Negative -> R.color.negative; else -> R.color.toast }, 10); setPadding(dp(16), dp(12), dp(16), dp(12))
        tone?.let { setCompoundDrawablesRelative(icon(it.icon, 20, android.R.color.white), null, null, null); compoundDrawablePadding = dp(10) }
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE; setOnClickListener { host.removeView(this) }
        elevation = dp(6).toFloat(); alpha = 0f; animate().alpha(1f).setDuration(160)
    }
    host.addView(v, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(16), 0, dp(16), bottom + dp(16)) })
    main.postDelayed({ if (v.parent != null) host.removeView(v) }, 5000L + message.length * 40L)
}

fun bytesText(n: Long) = if (n >= 1_000_000_000) "%.2fGB".format(n / 1e9) else "%.0fMB".format(n / 1e6)

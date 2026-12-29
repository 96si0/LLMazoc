package com.mobilellm.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.style.ReplacementSpan
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import com.mobilellm.core.Markdown
import com.mobilellm.core.Part
import com.mobilellm.core.drawable
import io.ratex.DisplayList
import io.ratex.RaTeXEngine
import io.ratex.RaTeXException
import io.ratex.RaTeXFontLoader
import io.ratex.RaTeXRenderer
import kotlin.math.ceil
import kotlin.math.min

/** 数式を組む。書いている途中は同じ式を何度も出すので、組んだ結果を取っておく。 */
private object Formulas {
    private class Made(val list: DisplayList?)
    private val made = LruCache<Triple<String, Boolean, Int>, Made>(200)

    /** 描けない式なら null。 */
    fun of(context: Context, latex: String, wide: Boolean, color: Int): DisplayList? {
        val key = Triple(latex, wide, color)
        made.get(key)?.let { return it.list }
        val list = if (!drawable(latex)) null else try {
            RaTeXFontLoader.ensureLoaded(context.applicationContext)
            RaTeXEngine.parseBlocking(latex, wide, color).takeIf { it.width > 0 && it.width < 2000 && it.height + it.depth < 500 }
        } catch (e: RaTeXException) { null } catch (e: LinkageError) { null }
        made.put(key, Made(list))
        return list
    }

    fun renderer(list: DisplayList, size: Float) = RaTeXRenderer(list, size * SCALE) { RaTeXFontLoader.getTypeface(it) }

    /** 数式の書体は小さく見えるので、周りの文字より少し大きくする。 */
    private const val SCALE = 1.12f
}

/** 文の中の数式。行に入りきらないときは、入る大きさに縮める。 */
private class FormulaSpan(private val list: DisplayList, private val room: Int) : ReplacementSpan() {
    private var size = 0f
    private var made: RaTeXRenderer? = null
    private var scale = 1f

    private fun fit(paint: Paint): RaTeXRenderer = made?.takeIf { size == paint.textSize } ?: Formulas.renderer(list, paint.textSize).also { size = paint.textSize; made = it; scale = min(1f, room / maxOf(1f, it.widthPx)) }

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        val r = fit(paint)
        if (fm != null) {
            paint.getFontMetricsInt(fm)
            fm.ascent = min(fm.ascent, -ceil(r.heightPx * scale).toInt()); fm.descent = maxOf(fm.descent, ceil(r.depthPx * scale).toInt())
            fm.top = min(fm.top, fm.ascent); fm.bottom = maxOf(fm.bottom, fm.descent)
        }
        return ceil(r.widthPx * scale).toInt()
    }

    override fun draw(c: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val r = fit(paint)
        c.save(); c.translate(x, y - r.heightPx * scale); c.scale(scale, scale); r.draw(c); c.restore()
    }
}

/** 文の中の数式に付ける印。描けない式なら null。 */
fun Context.formulaSpan(latex: String, wide: Boolean): Any? = Formulas.of(this, latex, wide, getColor(R.color.neutral))?.let { FormulaSpan(it, resources.displayMetrics.widthPixels - dp(40)) }

/** 独立した数式。幅が余れば中央に置く。 */
private class FormulaView(context: Context, list: DisplayList, size: Float) : View(context) {
    private val r = Formulas.renderer(list, size)
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(getDefaultSize(ceil(r.widthPx).toInt(), w), ceil(r.totalHeightPx).toInt() + paddingTop + paddingBottom)
    override fun getSuggestedMinimumWidth() = ceil(r.widthPx).toInt()
    override fun onDraw(c: Canvas) { c.save(); c.translate(maxOf(0f, (width - r.widthPx) / 2), paddingTop.toFloat()); r.draw(c); c.restore() }
}

/** モデルの返答1つ。文章、数式、表を縦に並べる。数式と表は、長く押すと書かれたままの文を [copy] に渡す。 */
class Reply(context: Context, private val copy: (String) -> Unit) : LinearLayout(context) {
    private var raw: String? = null
    private var shown = emptyList<Part>()

    init { orientation = VERTICAL; layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) } }

    /** 書いている途中は続けて呼ばれるので、変わったまとまりだけを作り直す。 */
    fun show(source: String) {
        if (source == raw) return
        raw = source
        val parts = Markdown.split(source).map { if (it is Part.Words) Part.Words(it.source.trim('\n')) else it }.filter { it.source.isNotBlank() }
        while (childCount > parts.size) removeViewAt(childCount - 1)
        parts.forEachIndexed { i, p ->
            if (i < childCount && shown.getOrNull(i) == p) return@forEachIndexed
            val old = getChildAt(i)
            if (p is Part.Words && old is TextView) return@forEachIndexed fill(old, p.source, i)
            if (old != null) removeViewAt(i)
            addView(when (p) {
                is Part.Words -> TextView(context).apply { type(Type.Body); setTextIsSelectable(true); fill(this, p.source, i) }
                is Part.Formula -> formula(p)
                is Part.Table -> table(p)
            }, i, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { if (i > 0) topMargin = context.dp(8) })
        }
        shown = parts
    }

    private fun fill(v: TextView, source: String, i: Int) { v.text = context.decorate(source); v.contentDescription = (if (i == 0) "返答: " else "") + Markdown.spoken(source) }

    private fun wide(child: View, name: String, source: String) = HorizontalScrollView(context).apply {
        isFillViewport = true; isHorizontalScrollBarEnabled = false; addView(child)
        child.contentDescription = name
        child.setOnLongClickListener { copy(source); true }
    }

    private fun formula(p: Part.Formula): View {
        val size = context.resources.displayMetrics.let { android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, Type.Body.size, it) }
        // 描けない式は、書かれたままを見せる
        val list = Formulas.of(context, p.latex, true, context.getColor(R.color.neutral)) ?: return TextView(context).apply { type(Type.Body); setTextIsSelectable(true); text = context.decorate("```\n${p.source}\n```") }
        return wide(FormulaView(context, list, size).apply { setPadding(0, context.dp(6), 0, context.dp(6)) }, "数式", p.source)
    }

    private fun table(p: Part.Table): View {
        val most = (context.resources.displayMetrics.widthPixels * 0.6f).toInt()
        val grid = TableLayout(context).apply {
            isStretchAllColumns = true
            dividerDrawable = context.surface(R.color.gray_300, 0).apply { setSize(0, maxOf(1, context.dp(1))) }; showDividers = SHOW_DIVIDER_MIDDLE
            (listOf(p.head) + p.rows).forEachIndexed { r, row ->
                addView(TableRow(context).apply {
                    if (r == 0) setBackgroundColor(context.getColor(R.color.gray_100))
                    row.forEachIndexed { c, cell ->
                        addView(context.text(context.decorate(cell), Type.Small).apply {
                            if (r == 0) typeface = weight(700)
                            setTextColor(context.getColor(R.color.neutral)); maxWidth = most; setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
                            gravity = when (p.align[c]) { Part.Align.Start -> Gravity.START; Part.Align.Center -> Gravity.CENTER_HORIZONTAL; Part.Align.End -> Gravity.END }
                            contentDescription = Markdown.spoken(cell)
                        })
                    }
                })
            }
        }
        return wide(grid, "表", p.source).apply { background = context.surface(0, 8, R.color.gray_300, 1); clipToOutline = true; setPadding(context.dp(1), context.dp(1), context.dp(1), context.dp(1)) }
    }
}

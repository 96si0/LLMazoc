package com.mobilellm.app

import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import com.mobilellm.core.Models
import com.mobilellm.core.Sampling
import com.mobilellm.core.Tuning
import java.util.Locale
import kotlin.math.roundToInt

/** 返答の作り方の調整。変えた値はすぐに保存し、画面を閉じたときに会話へ反映する。 */
class TuningActivity : RowsActivity() {
    override val heading = "返答の作り方"
    private var opened: Tuning? = null
    private var now: Tuning
        get() = app.settings.tuning
        set(v) { app.settings.tuning = v }

    override suspend fun rows(): List<View> {
        if (opened == null) opened = now
        val d = Tuning()
        val t = now
        val thinkingNote = Alert(this, Tone.Notice).apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) } }
        fun showThinking() {
            val given = now.thinkingRoom(now.contextTokens)
            thinkingNote.say(if (given < now.thinkingTokens) "今の max_output_tokens と context_length では、thinking_budget は${given}までになります。" else "")
        }
        showThinking()
        return listOf(
            text("次の発言から反映します。決めた値は、どのモデルにも使います。「推奨」は Gemma 4 の配布元が勧める値で、「標準」はこのアプリで決めた初期値です。"),
            flow(button("すべて初期値に戻す", icon = R.drawable.ic_rotate_ccw, small = true) { confirm("初期値に戻しますか", "この画面の設定をすべて戻します。system_prompt に書いた文も消えます。", "戻す") { now = Tuning(deep = now.deep, web = now.web, memory = now.memory); reload() } }),

            section("語の選び方"),
            slider("temperature", "語の選び方のばらつき。高いほど表現が多様になり、低いほど堅実になります。", "推奨", (t.sampling.temperature * 20).roundToInt(), (d.sampling.temperature * 20).roundToInt(), 0..40, { two(it / 20.0) }) {
                now = now.copy(sampling = now.sampling.copy(temperature = it / 20.0))
            },
            slider("top_p", "確率の合計がこの値になるまでの語を候補にします。低いほど無難になります。", "推奨", (t.sampling.topP * 20).roundToInt(), (d.sampling.topP * 20).roundToInt(), 1..20, { two(it / 20.0) }) {
                now = now.copy(sampling = now.sampling.copy(topP = it / 20.0))
            },
            topK(t),
            seed(t),

            section("考える量と返答の長さ"),
            choices("thinking_budget", "答える前に考える量の上限。計算や推理に強くなりますが、待ち時間が大きく延びます。少なすぎると、考えが途中で切れて答えを誤りやすくなります。考えた過程は、返答の上に畳んで表示します。会話の画面の「じっくり」を入れている間は、少なくとも1024トークンまで考えます。",
                listOf(0 to "考えない（標準）", 256 to "少し（256トークンまで）", 512 to "普通（512トークンまで）", 1024 to "多め（1024トークンまで）"), t.thinkingTokens) {
                now = now.copy(thinkingTokens = it); showThinking()
            },
            thinkingNote,
            choices("max_reviews", "「じっくり」のときに、答えを確かめ直す回数の上限。答えができた後に、考えが途中で切れていれば続きを考え、最後まで考えていれば別のやり方で確かめます。答えを変えるには、2回続けて同じ答えが出る必要があります。直すところがなければ、そこで終えます。1回ごとに、答えを1つ作るのと同じくらいの時間がかかります。端末が熱いときは減らします。",
                listOf(0 to "確かめ直さない", 1 to "1回まで（切れた考えの続きだけ）", 2 to "2回まで（標準）", 4 to "4回まで"), t.reviews) {
                now = now.copy(reviews = it)
            },
            slider("max_output_tokens", "1回の返答の長さの上限。超えた返答は途中で切れます。長くするほど、会話が早く要約されます。端末が熱い間は256までに減らします。", "標準", t.outputTokens / 128, d.outputTokens / 128, 1..8, { "${it * 128}トークン" }) {
                now = now.copy(outputTokens = it * 128); showThinking()
            },

            section("会話と指示"),
            choices("context_length", "一度に覚えておける会話の量（文脈長）。増やすと要約される回数が減ります。12B では、メモリの余裕が減って背後のアプリが終了しやすくなり、長い会話を開き直した後の最初の返答に数分かかることがあります。また、12B の8192で thinking_budget を256にすると、考えた過程が返答に混ざることがあります。変えると、モデルを読み込み直します。12B の最初の1回は1分以上かかることがあります。",
                listOf(4096 to "4096トークン（標準）", 6144 to "6144トークン（12B では4096になります）", Models.GemmaE2B.maxContextTokens to "${Models.GemmaE2B.maxContextTokens}トークン"), t.contextTokens) {
                now = now.copy(contextTokens = it); showThinking()
            },
            instructions(t),
            card(switch("speculative_decoding（標準はオン）", t.mtp) { on -> now = now.copy(mtp = on) }, text("続きの語を先読みして速くする機能（MTP）です。返答の質はほとんど変わりません。変えると、モデルを読み込み直します。", Type.Detail)),
        )
    }

    override fun onPause() {
        super.onPause()
        // ホームに戻っただけなら、次の依頼のときに反映される
        if (isFinishing && opened != null && opened != now) app.chat.retune()
    }

    private fun two(v: Double) = String.format(Locale.US, "%.2f", v)

    private fun slider(name: String, about: String, kind: String, value: Int, default: Int, range: IntRange, show: (Int) -> String, save: (Int) -> Unit): View {
        val title = text("", Type.Title); val shown = text("", Type.Small)
        fun title(v: Int) { title.text = name; shown.text = show(v) + if (v == default) "（$kind）" else "　${kind}は${show(default)}" }
        title(value)
        return card(title, shown.apply { setTextColor(getColor(R.color.neutral)) }, slider(range, value) { v, byUser -> title(v); if (byUser) save(v) }.apply { tag = "bar"; contentDescription = name }, text(about, Type.Detail))
    }

    private fun choices(name: String, about: String, options: List<Pair<Int, String>>, value: Int, save: (Int) -> Unit): View =
        card(text(name, Type.Title), text(about, Type.Detail), radios(options.map { it.second }, options.indexOfFirst { it.first == value }) { save(options[it].first) })

    /** 決めていなければ、モデルごとの初期値を使う。 */
    private fun topK(t: Tuning): View {
        val spec = app.settings.wanted
        val note = Alert(this).apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) } }
        fun note() { note.say(if (now.sampling.topK(spec) == 1) "いま選んでいる ${spec.label} は、いつも最も確率の高い語を選びます。この間は、temperature と top_p を変えても返答は変わりません。" else "") }
        note()
        val bar = slider("top_k", "確率の高い順に、何語までを候補にするか。1にすると、いつも最も確率の高い語を選びます。", "推奨", t.sampling.topK(spec), Sampling.RECOMMENDED_TOP_K, 1..Sampling.MAX_TOP_K, { "$it" }) {
            now = now.copy(sampling = now.sampling.copy(topK = it)); note()
        }
        bar.setPadding(0, dp(12), 0, dp(4)); bar.background = null
        bar.visibility = if (t.sampling.topK == null) View.GONE else View.VISIBLE
        return card(switch("top_k を自分で決める（標準はオフ）", t.sampling.topK != null) { on ->
            now = now.copy(sampling = now.sampling.copy(topK = if (on) bar.findViewWithTag<SeekBar>("bar").progress else null))
            bar.visibility = if (on) View.VISIBLE else View.GONE; note()
        }, text("オフなら、12B は${Models.Gemma12B.topK}（推奨）、E2B は${Models.GemmaE2B.topK}にします。E2B は、${Models.GemmaE2B.topK}のほうが頼んだ操作を取り違えにくいためです。加えたモデルでは、ファイルに書かれた配布元の値を使います。", Type.Detail), bar, note)
    }

    private fun seed(t: Tuning): View {
        val number = field("${t.sampling.seed ?: 0}", name = "seed", max = 9).apply { inputType = InputType.TYPE_CLASS_NUMBER; visibility = if (t.sampling.seed == null) View.GONE else View.VISIBLE }
        fun save() { now = now.copy(sampling = now.sampling.copy(seed = if (number.visibility == View.VISIBLE) number.text.toString().toIntOrNull() ?: 0 else null)) }
        number.onChange { save() }
        return card(switch("seed を固定する（標準はオフ）", t.sampling.seed != null) { on -> number.visibility = if (on) View.VISIBLE else View.GONE; save() },
            text("語を選ぶときの乱数の種。固定すると、同じ状況では同じ返答になりやすくなります。設定を比べるときに使います。", Type.Detail), number)
    }

    private fun instructions(t: Tuning): View = card(
        text("system_prompt", Type.Title), text("アプリの基本の指示に書き足す文です。口調や答え方の希望を書くと、毎回モデルに伝えます。${Tuning.MAX_INSTRUCTIONS}字まで。長いほど、覚えておける会話が減ります。", Type.Detail),
        field(t.instructions, "例: です・ます調で、理由も添えてください。", "system_prompt", Tuning.MAX_INSTRUCTIONS).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; minLines = 2; gravity = android.view.Gravity.TOP
            onChange { now = now.copy(instructions = text.toString()) }
        })

    private fun EditText.onChange(action: () -> Unit) = addTextChangedListener(object : TextWatcher {
        override fun afterTextChanged(s: Editable) = action()
        override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
    })
}

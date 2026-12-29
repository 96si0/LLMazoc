package com.mobilellm.app

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import com.mobilellm.core.*
import com.mobilellm.data.ChatStore
import com.mobilellm.data.Db
import com.mobilellm.data.Notes
import com.mobilellm.tools.CalendarTools
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/**
 * 端末での確認用。PC の bench/tools/run_app.py から起動する。
 * quality: 計測と同じ問題を、このアプリの推論部で解く。 scenario: ループを通した会話・中断・ツール。 switch: モデルの切り替え。
 * calendar: 試験用カレンダーの用意と片付け。 tools: 本物のツール。 talk: 30回の会話。
 */
class CheckActivity : Activity() {
    private val app get() = application as HarnessApp
    private lateinit var out: File

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setShowWhenLocked(true); setTurnScreenOn(true)
        setContentView(TextView(this).apply { text = "端末での確認を実行中"; setPadding(60, 200, 60, 60) })
        out = File(getExternalFilesDir("results"), "${intent.getStringExtra("tag")}.jsonl").apply { delete() }
        val spec = when (intent.getStringExtra("model")) {
            "12b" -> Models.Gemma12B
            // 計測で転送したファイルを使う
            "gguf", "gguf-cpu" -> ModelSpec("check-gguf", "GGUF", "gemma-4-E2B-it-Q4_0.gguf", if (intent.getStringExtra("model") == "gguf") Compute.Gpu else Compute.Cpu, false, Limits.Gemma12B, topK = 1, seesImages = false, engine = EngineKind.LlamaCpp)
            else -> Models.GemmaE2B
        }
        if (intent.getStringExtra("mode") == "look") return look(intent.getIntExtra("limit", 0))
        if (intent.getStringExtra("mode") == "chat") { CoroutineScope(Dispatchers.Main).launch { chat(spec, intent.getStringExtra("steps")!!.split(",")) }; return }
        CoroutineScope(Dispatchers.Default).launch { app.chat.occupy { withContext(Dispatchers.Default) { check(spec) } } }
    }

    /** 数式と表の見た目を確かめる。モデルは使わない。 */
    private fun look(n: Int) {
        val deep = "\\sqrt{".repeat(38) + "x" + "}".repeat(38)
        val texts = listOf(
            """2次方程式 ${'$'}ax^2+bx+c=0${'$'} の解は、${'$'}a \neq 0${'$'} のとき次のとおりです。
${'$'}${'$'}x = \frac{-b \pm \sqrt{b^2-4ac}}{2a}${'$'}${'$'}
ここで判別式 ${'$'}D = b^2-4ac${'$'} の符号により、解の個数が ${'$'}\frac{1}{2}${'$'} や ${'$'}\sum_{k=1}^{n} k${'$'} のような行の高い式でも、前後の行と重ならないことを確かめます。

| 条件 | 解 | 個数 |
|:--|:-:|--:|
| ${'$'}D>0${'$'} | 異なる**2つの実数解** | 2 |
| ${'$'}D=0${'$'} | 重解 ${'$'}-\frac{b}{2a}${'$'} | 1 |
| ${'$'}D<0${'$'} | 実数解なし | 0 |

値段の ${'$'}5 と ${'$'}10 は、そのまま出ます。""",
            """\[ \int_{-\infty}^{\infty} e^{-x^2}\,dx = \sqrt{\pi}, \quad \lim_{n\to\infty}\left(1+\frac{1}{n}\right)^n = e, \quad \sum_{n=1}^{\infty}\frac{1}{n^2}=\frac{\pi^2}{6} \]
\begin{pmatrix} a & b \\ c & d \end{pmatrix}
\begin{cases} x+y=3 \\ x-y=1 \end{cases}
${'$'}${'$'}
\begin{aligned}
f(x) &= (x+1)^2 \\
&= x^2+2x+1
\end{aligned}
${'$'}${'$'}
${'$'}${'$'}速度 = \frac{\text{距離}}{\text{時間}}${'$'}${'$'}
| 項目 | E2B の特徴 | 12B の特徴 | 向いている使い方 | 備考 |
|---|---|---|---|---|
| 速さ | 短い質問なら1秒ほどで返る | 10秒ほどかかる | 急ぐときは E2B、難しい依頼は 12B | 温度で変わる |
| 大きさ | 2.48GB | 6.88GB | `context_length` は両方 4096 | ${'$'}\approx 2.8${'$'} 倍 |
描けない式: ${'$'}\undefinedcommand{x}${'$'}
${'$'}${'$'}\undefinedcommand{x}${'$'}${'$'}
長い式 ${'$'}a_1+a_2+a_3+a_4+a_5+a_6+a_7+a_8+a_9+a_{10}+a_{11}+a_{12}+a_{13}+a_{14}+a_{15}${'$'} は縮めます。""",
            "深い式 ${'$'}${'$'}$deep${'$'}${'$'}\n${'$'}${'$'}$deep${'$'}${'$'}")
        val reply = Reply(this) { android.util.Log.i("look", "写す: $it") }
        setContentView(android.widget.ScrollView(this).apply { setPadding(dp(16), dp(60), dp(16), dp(30)); addView(reply) })
        // 1文字ずつ届くときと同じように、途中の形も描いてみる
        val t = texts[n]; val began = System.nanoTime(); var i = 0
        while (i < t.length) { i = minOf(t.length, i + 7); reply.show(t.take(i)) }
        android.util.Log.i("look", "$n: ${t.length}字、${reply.childCount}個、${(System.nanoTime() - began) / 1_000_000}ミリ秒")
    }

    /** 時間を短くするため、ふだんは1つおきに半分だけ解く。全部解くのは "full" を付けたときだけ。 */
    private fun <T> List<T>.part() = if (intent.getBooleanExtra("full", false)) this else filterIndexed { i, _ -> i % 2 == 0 }

    /** 指定がなければ初期値で確かめる。利用者が保存した設定は使わず、書き換えもしない。 */
    private fun trial() = (intent.getStringExtra("tune") ?: "").split(",").filter { "=" in it }.fold(Tuning()) { t, pair ->
        val (key, v) = pair.split("=")
        when (key) {
            "k" -> t.copy(sampling = t.sampling.copy(topK = v.toInt())); "p" -> t.copy(sampling = t.sampling.copy(topP = v.toDouble()))
            "t" -> t.copy(sampling = t.sampling.copy(temperature = v.toDouble())); "seed" -> t.copy(sampling = t.sampling.copy(seed = v.toInt()))
            "think" -> t.copy(thinkingTokens = v.toInt()); "out" -> t.copy(outputTokens = v.toInt()); "ctx" -> t.copy(contextTokens = v.toInt())
            "mtp" -> t.copy(mtp = v == "1"); "deep" -> t.copy(deep = v == "1"); "reviews" -> t.copy(reviews = v.toInt()); "web" -> t.copy(web = v == "1"); "mem" -> t.copy(memory = v == "1"); else -> error("知らない設定: $key")
        }
    }

    /**
     * 画面の操作と同じ入口を通して、会話を動かす。会話は保存されるので、利用者のものを退避してから使う。
     * 手順: s=短い依頼を送る、l=長い依頼を送る、q=次の発言を予約する、x=中断、i=終わるまで待つ、n=新しい会話、数字=ミリ秒待つ。
     */
    private suspend fun chat(spec: ModelSpec, steps: List<String>) {
        app.trial = trial()
        suspend fun calm() { app.chat.state.first { it.busySince == null && !it.answering } }
        calm(); app.chat.choose(spec, load = false); calm(); app.chat.open(null); calm()
        startForegroundService(android.content.Intent(this, TurnService::class.java))
        for (step in steps) {
            val t0 = System.nanoTime()
            when (step) {
                "s" -> app.chat.send("What is 6 times 7? Number only.", files = emptyList())
                "l" -> app.chat.send("Write a story of about 150 words about a lighthouse.", files = emptyList())
                "q" -> app.chat.queue("What is 6 times 7? Number only.")
                "x" -> app.chat.stop()
                "i" -> calm()
                "n" -> { app.chat.open(null); calm() }
                else -> delay(step.toLong())
            }
            if (step == "i") {
                val turns = app.chat.state.value.lines.filter { it.end != null }
                emit("step") { put("step", "会話"); put("sec", since(t0)); put("ends", turns.joinToString(" / ") { l -> l.end.toString().take(110) }); put("draft", app.chat.state.value.draft); put("avail_mb", availableMb()); put("lit", getSystemService(android.os.PowerManager::class.java).isInteractive) }
            }
        }
        stopService(android.content.Intent(this, TurnService::class.java))
        app.trial = null
        emit("done") {}
    }

    private suspend fun check(spec: ModelSpec) {
        try {
            app.trial = trial()
            emit("tuning") { put("value", app.tuning.toString()) }
            when (intent.getStringExtra("mode")) {
                "quality" -> quality(spec)
                "scenario" -> scenario(spec, intent.getStringExtra("steps")?.split(","))
                "switch" -> switch()
                "calendar" -> calendar(intent.getStringExtra("steps")!!)
                "tools" -> realTools(spec)
                "calls" -> calls(spec, intent.getStringExtra("steps")?.split(",") ?: listOf("now"))
                "deny" -> deny(spec)
                "tune" -> tune(spec)
                "hard" -> hard(spec)
                "thought" -> thought(spec)
                "image" -> image(spec)
                "agent" -> for (s in (intent.getStringExtra("steps") ?: "deep,file,web").split(",")) agent(spec, s)
                "seeds" -> seeds(spec, intent.getIntExtra("limit", 60))
                "voice" -> voice()
                "ctx" -> context(spec.copy(maxContextTokens = maxOf(spec.maxContextTokens, app.tuning.contextTokens)))
                "talk" -> talk(spec, intent.getIntExtra("limit", 30), tidy = intent.getStringExtra("steps") != "notidy")
            }
        } catch (t: Throwable) {
            Log.e("Check", "failed", t)
            emit("error") { put("where", "top"); put("message", t.toString() + " / " + t.cause) }
        }
        app.models.unload()
        app.trial = null
        emit("done") {}
    }

    private class Ask(val text: String, val want: List<String>, val files: List<FileRef> = emptyList())

    /** 考え直し、添付、Web を、本番と同じループと取り込みの処理で確かめる。操作のツールは偽物にする。 */
    private suspend fun agent(spec: ModelSpec, id: String) {
        // "deep2:1" のように書くと、その番号の問題だけを解き、考えた過程も記録する
        val step = id.substringBefore(":"); val only = id.substringAfter(":", "").toIntOrNull()
        val base = app.tuning
        val web = step == "web" || step == "page"
        app.trial = base.copy(deep = base.deep || step.startsWith("deep"), web = base.web || web)
        suspend fun take(f: File) = app.attachments.import(android.net.Uri.fromFile(f), app.tuning.contextTokens / 4, 2)
        var shelf = emptyList<FileRef>()
        val asks: List<List<Ask>> = when (step) {
            "deep" -> listOf(
                "1から100までの整数のうち、各位の数字の和が7になるものは何個ありますか。" to "8", "2027年1月15日は金曜日です。2027年7月1日は何曜日ですか。" to "木曜",
                "3人兄弟の年齢の合計は44歳です。長男は次男より4歳上、次男は三男より5歳上です。三男は何歳ですか。" to "10", "3時と4時の間で、時計の長針と短針が重なるのは3時何分ですか。1分未満は切り捨ててください。" to "16",
                "6%の食塩水200gと16%の食塩水300gを混ぜ、さらに水を100g加えました。何%の食塩水になりますか。" to "10", "Aは「Bは嘘つきだ」、Bは「Cは嘘つきだ」、Cは「AもBも嘘つきだ」と言いました。正直者は1人だけです。誰ですか。" to "B",
                "赤玉5個、白玉4個、青玉3個が入った袋から同時に2個取り出すとき、同じ色になる確率を分数で答えてください。" to "19/66", "12と18と30の最小公倍数に、最大公約数を足すといくつですか。" to "186",
                "1、1、2、3、5と、前の2つの数を足して続く数列の15番目の数は何ですか。" to "610", "長さ120mで秒速15mの列車が、長さ480mのトンネルに入り始めてから出終わるまで何秒かかりますか。" to "40",
            ).part().map { (q, a) -> listOf(Ask("$q 答えだけを書いてください。", listOf(a))) }
            // 下書きで間違えやすい、手数の多い問題。見直しで直るかを見る
            "deep2" -> listOf(
                "1から200までの整数のうち、3の倍数でも5の倍数でもないものをすべて足すと、いくつですか。" to "10732",
                "10円、50円、100円の硬貨を使って、ちょうど300円を払う方法は何通りありますか。使わない硬貨があってもかまいません。" to "16",
                "2027年1月1日は金曜日です。2027年に、13日の金曜日は何回ありますか。" to "1",
                "1から500までの整数をすべて書き並べると、数字の7は何回書かれますか。" to "100",
                "男子4人と女子3人が1列に並びます。女子どうしが隣り合わない並び方は何通りですか。" to "1440",
                "3の100乗を7で割った余りはいくつですか。" to "4",
            ).take(intent.getIntExtra("limit", 9)).map { (q, a) -> listOf(Ask("$q 答えだけを書いてください。", listOf(a))) }
            "file" -> {
                val pdf = File(cacheDir, "会員規約.pdf").also { f ->
                    val d = android.graphics.pdf.PdfDocument(); val p = android.graphics.Paint().apply { textSize = 13f }
                    val facts = mapOf(5 to "年会費は4,800円とし、毎年4月に引き落とす。", 7 to "退会するときは、退会希望日の30日前までに届け出る。")
                    for (n in 1..8) d.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(595, 842, n).create()).let { page ->
                        for (i in 0 until 20) page.canvas.drawText(if (i == 9 && n in facts) facts.getValue(n) else "第${n}章の${i + 1} 施設の利用に当たっては、係員の案内に従い、静かに行動すること。", 40f, 60f + i * 36, p)
                        d.finishPage(page)
                    }
                    f.outputStream().use(d::writeTo); d.close()
                }
                val memo = File(cacheDir, "集合.txt").also { it.writeBytes("集合は北口、時刻は7時45分。雨のときは体育館。".toByteArray(charset("Shift_JIS"))) }
                val card = File(cacheDir, "掲示.png").also { f ->
                    val b = android.graphics.Bitmap.createBitmap(1600, 1000, android.graphics.Bitmap.Config.ARGB_8888); val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = 90f }
                    android.graphics.Canvas(b).apply { drawColor(android.graphics.Color.WHITE); listOf("臨時休業のお知らせ", "1月20日(水)は休みます", "電話 03-1234-5678").forEachIndexed { i, s -> drawText(s, 120f, 220f + i * 220, p) } }
                    f.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                }
                val rules = take(pdf)
                emit("step") { put("step", "取り込み"); put("種類", rules.joinToString { "${it.kind} ${it.chars}字 冒頭${it.excerpt.length}字" }) }
                listOf(
                    listOf(Ask("年会費はいくらですか。", listOf("4,800|4800"), rules), Ask("退会の届け出は、いつまでに要りますか。", listOf("30"))),
                    listOf(Ask("休みの日と電話番号を教えてください。", listOf("20", "1234-5678"), take(card)), Ask("雨のときはどこに集まりますか。", listOf("体育館"), take(memo)), Ask("最初に送った掲示の、休みの曜日は？", listOf("水"))),
                )
            }
            "shelf" -> {
                shelf = (1..6).flatMap { n ->
                    val fact = mapOf(2 to "宿泊費の上限は1泊11,000円とする。", 4 to "在宅勤務は週3日までとし、前日の17時までに申請する。", 6 to "結婚休暇は連続5日とする。")[n]
                    take(File(cacheDir, "規程$n.txt").also { f -> f.writeText((1..120).joinToString("\n") { i -> if (i == 60 && fact != null) "第${i}条 $fact" else "第${i}条 この規程の${n}編${i}項は、関係する部署と相談のうえ、必要に応じて見直すことがある。" }) })
                }
                listOf(listOf(Ask("出張の宿泊費は、1泊いくらまでですか。", listOf("11,000|11000")), Ask("在宅勤務は週に何日までで、いつまでに申請しますか。", listOf("3", "17"))), listOf(Ask("結婚休暇は何日ですか。", listOf("5")), Ask("ありがとう。「忙しい」を英語にして", listOf("busy|Busy"))))
            }
            "page" -> listOf(listOf(Ask("https://ja.wikipedia.org/wiki/%E5%AF%8C%E5%A3%AB%E5%B1%B1 を読んで、富士山の標高と、世界文化遺産に登録された年を教えてください。", listOf("3776|3,776|3775|3,775", "2013"))), listOf(Ask("https://example.com を読んで、何のためのページか教えてください。", listOf("例"))))
            "web" -> listOf(listOf(Ask("東京スカイツリーの高さと、開業した年月を Web で調べて教えてください。", listOf("634", "2012"))), listOf(Ask("いまの日本の総理大臣は誰ですか。", listOf(""))))
            else -> error("知らない確認: $step")
        }
        val store = ChatStore(Db(":memory:")); var talk = 0L
        val stubs = InitialTools.all.map { t -> Stub(t, if (t.effect == Effect.Write) Risk.Confirm else Risk.Auto) { ToolResult.Ok(JsonArray(emptyList())) } }
        val gate = ToolGate(ToolRegistry(stubs + app.web.search + app.web.read + FileTool(app::resultChars, { shelf }) { store.files(talk) }))
        for (group in if (only == null) asks else listOf(asks[only])) {
            val contexts = Contexts(store, InitialTools.all + ResearchTools.all, app::tuning, { Around(library = shelf.isNotEmpty()) }) { LocalDate.of(2026, 12, 28) }
            talk = store.createConversation("確認")
            for (a in group) {
                val active = app.models.ensure(spec)
                app.web.permit(a.text)
                val t = System.nanoTime(); var end: TurnEnd? = null; val tools = mutableListOf<String>(); val drafts = mutableListOf<String>(); val now = StringBuilder(); var at = 0; var problem: Throwable? = null
                AgentLoop(contexts.manager(active), gate, store, { false }, app.monitor.load, active.spec.limits).run(talk, a.text, files = a.files, hint = hintFrom(store.files(talk) + a.files, a.text, app.resultChars() * 6 / 10) + libraryHint(shelf, a.text, app.resultChars() * 6 / 10)).collect { e ->
                    when (e) {
                        is TurnEvent.TextDelta -> { if (e.step != at) { now.clear(); at = e.step }; now.append(e.text) }
                        is TurnEvent.Withdrawn -> { drafts += now.toString(); now.clear() }
                        is TurnEvent.ToolRecord -> tools += "${e.name}${e.args}:${e.state}${e.source?.let { "<" + it.replace('\n', ' ') + ">" }.orEmpty()}"
                        is TurnEvent.Problem -> problem = e.cause
                        is TurnEvent.Ended -> end = e.end
                        else -> {}
                    }
                }
                val answers = drafts + end!!.text
                val thought = store.shown(talk).last().thought.orEmpty()
                fun right(text: String) = text.replace(",", "").let { s -> a.want.all { w -> w.replace(",", "").split("|").any { it in s } } && (!step.startsWith("deep") || a.want.single() == "B" || Regex("[\\d/]+").findAll(s).map { it.value }.toSet() == Regex("[\\d/]+").findAll(a.want.single()).map { it.value }.toSet()) }
                emit("step") {
                    put("step", step); put("q", a.text.take(24)); put("sec", since(t)); put("ok", right(end!!.text)); if (step.startsWith("deep")) put("最初", right(answers.first()))
                    put("end", end!!::class.simpleName); put("見直し", Regex("見直し \\d回目").findAll(thought).count()); put("考えた字数", thought.length)
                    put("tools", tools.joinToString(" ")); if (only != null) put("thought", thought); put("answers", answers.joinToString(" → ") { it.take(150) }); problem?.let { put("problem", "$it / ${it.cause}") }; put("avail_mb", availableMb())
                }
            }
            contexts.reset()
        }
        app.attachments.sweep { app.store.filePaths() }
        app.trial = base
    }

    /** 端末の中だけで動く音声入力と読み上げが使えるか。録音はしない。 */
    private suspend fun voice(): Unit = withContext(Dispatchers.Main) {
        val on = android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(this@CheckActivity)
        emit("step") { put("端末内の音声認識", on) }
        if (!on) return@withContext
        val got = kotlinx.coroutines.CompletableDeferred<String>()
        val r = android.speech.SpeechRecognizer.createOnDeviceSpeechRecognizer(this@CheckActivity)
        r.checkRecognitionSupport(android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "ja-JP"), mainExecutor, object : android.speech.RecognitionSupportCallback {
            override fun onSupportResult(s: android.speech.RecognitionSupport) { got.complete("入っている=${s.installedOnDeviceLanguages} 取得中=${s.pendingOnDeviceLanguages} 対応=${s.supportedOnDeviceLanguages}") }
            override fun onError(error: Int) { got.complete("エラー $error") }
        })
        val said = kotlinx.coroutines.withTimeoutOrNull(10_000) { got.await() } ?: "応答なし"
        emit("step") { put("言語", said) }
        r.destroy()
    }

    /** 画像を読めるか、メモリに収まるかを見る。画像はその場で描くので、正しい答えが分かっている。 */
    private suspend fun image(spec: ModelSpec) {
        fun draw(name: String, paint: (android.graphics.Canvas, android.graphics.Paint) -> Unit) = File(cacheDir, name).also { f ->
            val b = android.graphics.Bitmap.createBitmap(1000, 750, android.graphics.Bitmap.Config.ARGB_8888)
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            android.graphics.Canvas(b).apply { drawColor(android.graphics.Color.WHITE); paint(this, p) }
            f.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
        }.path
        val shapes = draw("shapes.jpg") { c, p ->
            p.color = android.graphics.Color.RED; for (i in 0..2) c.drawCircle(180f + i * 300, 220f, 100f, p)
            p.color = android.graphics.Color.BLUE; for (i in 0..1) c.drawRect(200f + i * 350, 450f, 400f + i * 350, 650f, p)
        }
        val receipt = draw("receipt.jpg") { c, p ->
            p.color = android.graphics.Color.BLACK; p.textSize = 52f
            listOf("みどり商店", "2027年1月15日 18:42", "りんご   3個   480円", "食パン   1個   265円", "牛乳     2本   396円", "合計          1,141円").forEachIndexed { i, s -> c.drawText(s, 90f, 110f + i * 105, p) }
        }
        for (tokens in (intent.getStringExtra("steps") ?: "280").split(",").map { it.toInt() }) {
            val t0 = System.nanoTime(); val before = availableMb()
            val a = app.models.ensure(spec.copy(vision = true, imageTokens = tokens))
            emit("step") { put("step", "読み込み"); put("画像トークン", tokens); put("sec", since(t0)); put("avail_before", before); put("avail_mb", availableMb()) }
            for ((name, path, ask) in listOf(
                Triple("図形", shapes, listOf("赤い丸はいくつ、青い四角はいくつありますか。" to "3", "丸は何色ですか。" to "赤")),
                Triple("レシート", receipt, listOf("合計はいくらですか。" to "1,141", "食パンの値段と、買った日付は？" to "265")),
            )) {
                val talk = a.model.open(ConversationSeed(systemPrompt(LocalDate.of(2026, 12, 28)), emptyList(), emptyList(), sampling = Sampling.Steady))
                try {
                    ask.forEachIndexed { i, (q, want) ->
                        val t = System.nanoTime(); val out = StringBuilder(); var end: ModelEvent.Finished? = null
                        talk.send(ModelInput.User(q, if (i == 0) listOf(path) else emptyList()), 80).collect { when (it) { is ModelEvent.TextDelta -> out.append(it.text); is ModelEvent.Finished -> end = it; else -> {} } }
                        emit("step") { put("step", "$name ${i + 1}"); put("sec", since(t)); put("in", end?.stats?.inputTokens); put("tokens", talk.tokenCount); put("avail_mb", availableMb()); put("ok", want in out || want.replace(",", "") in out); put("text", out.toString().take(80)) }
                    }
                } finally { talk.close() }
            }
        }
    }

    /** モデルが勝手に考え始めたときと同じ経路を、答えの一部を思考とみなすことで必ず通す。取り除く処理の有無で比べる。 */
    private suspend fun thought(spec: ModelSpec) {
        for (drop in listOf(false, true)) {
            val m = ModelManager(com.mobilellm.engine.LiteRtBackend(File(cacheDir, "litertlm"), { n -> File("/data/local/tmp/llmbench", n).takeIf { it.canRead() } }, "答えは" to "。", drop))
            val a = m.ensure(spec); emit("case") { put("段階", "読み込み"); put("取り除く", drop) }
            repeat(if (spec.id == Models.Gemma12B.id) 1 else 2) { round ->
                val talk = a.model.open(ConversationSeed("必ず「答えは」で始まる短い1文で答え、続けて「以上」と書いてください。例: 答えは3です。以上", emptyList(), emptyList(), sampling = Sampling.Steady))
                emit("case") { put("段階", "会話を開いた") }
                val out = StringBuilder(); var done = 0; var why = ""
                try {
                    for (q in listOf("2たす3は？", "それに4を足すと？", "最初の答えは？")) { talk.send(ModelInput.User(q), 64).collect { if (it is ModelEvent.TextDelta) out.append(it.text) }; out.append(" / "); done++; emit("case") { put("段階", "送信 $done"); put("text", out.toString().take(120)) } }
                } catch (e: ModelException) { why = (e.cause?.message ?: e.message ?: "").take(120) } finally { talk.close() }
                emit("step") { put("取り除く", drop); put("回", round + 1); put("通った送信", done); put("text", out.toString().take(120)); put("why", why) }
            }
            m.unload()
        }
    }

    /** 種を変えながら同じ依頼を繰り返し、生成の異常終了を数える。考えない設定でもモデルが勝手に考え始めたときの確認に使う。 */
    private suspend fun seeds(spec: ModelSpec, count: Int) {
        val active = app.models.ensure(spec)
        // 12B は入力を読むのが遅いので、ツールは1つに絞る
        val tools = InitialTools.all.filter { it.name == "set_timer" }.map { it.toOpenApi(LocalDate.of(2026, 12, 28)) }
        val asks = listOf("3時間半は何分？", "洗濯が終わる40分後に教えて")
        var broken = 0; var follow = 0
        for (seed in 1..count) {
            val text = asks[seed % asks.size]
            // "think" なら、思考を始める印を指示に混ぜて、勝手に考える状態を起こしやすくする
            val head = if (intent.getStringExtra("steps") == "think") "<|think|>" else ""
            val talk = active.model.open(ConversationSeed(head + systemPrompt(LocalDate.of(2026, 12, 28)), tools, emptyList(), sampling = app.tuning.sampling.copy(seed = seed), thinkingTokens = active.spec.limits.thinkingTokens))
            val t = System.nanoTime()
            val out = StringBuilder(); var end: ModelEvent.Finished? = null; var stage = "1回目"
            suspend fun ask(input: ModelInput) { out.clear(); talk.send(input, 96).collect { when (it) { is ModelEvent.TextDelta -> out.append(it.text); is ModelEvent.Finished -> end = it; else -> {} } } }
            try {
                ask(ModelInput.User(text))
                // 次の送信も通ることを確かめる。ツールを呼んだなら結果を返し、その後にもう1回話す
                stage = "続き"
                end!!.calls.firstOrNull()?.let { ask(ModelInput.ToolResults(end!!.calls.map { c -> ToolReply(c.name, "{\"ok\":true}") })) }
                ask(ModelInput.User("ありがとう")); follow++
                emit("case") { put("seed", seed); put("sec", since(t)); put("tokens", talk.tokenCount) }
            } catch (e: ModelException) {
                broken++
                emit("step") { put("seed", seed); put("stage", stage); put("text", text); put("got", out.toString().take(60)); put("why", (e.cause?.message ?: e.message ?: "").take(110)) }
            } finally { talk.close() }
        }
        emit("step") { put("回数", count); put("異常終了", broken); put("続けて話せた", follow) }
    }

    /** 文脈長を変えて、メモリ、待ち時間、埋まるまで読ませた後の正しさを見る。画面では選べない長さも試せる。 */
    private suspend fun context(spec: ModelSpec) {
        val before = availableMb()
        val t0 = System.nanoTime()
        val a = app.models.ensure(spec)
        emit("step") { put("step", "読み込み"); put("sec", since(t0)); put("ctx", a.spec.contextTokens); put("avail_before", before); put("avail_mb", availableMb()) }
        val facts = listOf("倉庫の鍵の番号は4827" to ("倉庫の鍵の番号は？" to "4827"), "会議室の名前は「すずらん」" to ("会議室の名前は？" to "すずらん"),
            "荷物が届くのは木曜の18時" to ("荷物が届くのは何曜の何時？" to "木曜"), "合言葉は「青い灯台」" to ("合言葉は？" to "青い灯台"))
        val things = listOf("花壇", "廊下", "台所", "本棚", "物置", "玄関", "窓", "机")
        val acts = listOf("掃除した", "片付けた", "点検した", "写真に撮った", "少し直した", "そのままにした")
        val system = "渡された記録を覚えて、質問に短く答えてください。"
        val chunks = List(if (a.spec.contextTokens > 6000) 4 else 2) { c ->
            "記録の${c + 1}つ目です。読んだら「はい」とだけ答えてください。\n" + List(76) { i ->
                if (i == 38) facts[c].first + "です。" else "${c + 1}-${i + 1}: ${things[(i * 5 + c) % 8]}を${acts[(i * 7 + c) % 6]}。天気は${listOf("晴れ", "曇り", "雨")[(i + c) % 3]}。"
            }.joinToString("\n")
        }
        val past = mutableListOf<SeedMessage>()
        var talk = a.model.open(ConversationSeed(system, emptyList(), emptyList(), sampling = Sampling.Steady))
        suspend fun say(step: String, text: String, want: String? = null) {
            val t = System.nanoTime(); var first = 0.0; val out = StringBuilder(); var end: ModelEvent.Finished? = null
            talk.send(ModelInput.User(text), 64).collect { when (it) { is ModelEvent.TextDelta -> { if (first == 0.0) first = since(t); out.append(it.text) }; is ModelEvent.Finished -> end = it; else -> {} } }
            past += SeedMessage.User(text); past += SeedMessage.Model(out.toString())
            emit("step") {
                put("step", step); put("sec", since(t)); put("first", first); put("in", end?.stats?.inputTokens); put("tokens", talk.tokenCount); put("avail_mb", availableMb()); put("text", out.toString().take(60))
                want?.let { put("ok", it in out) }
            }
        }
        say("短い依頼", "こんにちは。")
        chunks.forEachIndexed { i, c -> say("記録 ${i + 1}", c) }
        chunks.indices.forEach { i -> say("質問 ${i + 1}", facts[i].second.first, facts[i].second.second) }
        // 要約の後と同じように、履歴の半分だけで作り直す
        talk.close()
        val t = System.nanoTime()
        talk = a.model.open(ConversationSeed(system, emptyList(), past.take(2 + chunks.size), warm = true, sampling = Sampling.Steady))
        emit("step") { put("step", "半分で作り直し"); put("sec", since(t)); put("avail_mb", availableMb()) }
        say("作り直しの後", facts[0].second.first, facts[0].second.second)
        talk.close()
    }

    /** 何段かの計算や推理が要る問題。考える量で正解率が変わるかを見る。 */
    private suspend fun hard(spec: ModelSpec) {
        val problems = listOf(
            "ある店でノート3冊とペン2本を買うと760円、ノート1冊とペン4本を買うと520円です。ノート1冊は何円ですか。" to "200",
            "14時25分に家を出て、駅まで18分歩き、7分待って電車に34分乗りました。着いた時刻は何時何分ですか。" to "15時24分",
            "1000円で120円のパンを3個と85円の牛乳を2本買いました。おつりは何円ですか。" to "470",
            "5人で6時間かかる作業を、同じ速さの3人ですると何時間かかりますか。" to "10",
            "定価4800円の品が25%引きになり、さらにその値段から10%引きになりました。いくらですか。" to "3240",
            "兄は弟より5歳年上です。3年前、兄の年齢は弟の年齢の2倍でした。弟はいま何歳ですか。" to "8",
            "時速4.8kmで25分歩くと、何メートル進みますか。" to "2000",
            "1から50までの整数のうち、3の倍数でも5の倍数でもないものは何個ありますか。" to "27",
            "3月14日が土曜日の年、4月5日は何曜日ですか。" to "日曜",
            "AはBより背が高く、CはAより高く、DはBより低いです。2番目に背が高いのは誰ですか。記号で答えてください。" to "A",
        ).part()
        val a = app.models.ensure(spec)
        var ok = 0
        for ((q, want) in problems) {
            val t0 = System.nanoTime(); val out = StringBuilder(); var end: ModelEvent.Finished? = null
            val talk = a.model.open(ConversationSeed(systemPrompt(LocalDate.of(2026, 12, 28)), emptyList(), emptyList(), sampling = app.tuning.sampling, thinkingTokens = a.spec.limits.thinkingTokens))
            try {
                talk.send(ModelInput.User("$q 答えだけを書いてください。"), a.spec.limits.generationTokens).collect {
                    when (it) { is ModelEvent.TextDelta -> out.append(it.text); is ModelEvent.Finished -> end = it; else -> {} }
                }
            } finally { talk.close() }
            // 答えだけを求めているので、違う数字が混ざっていれば誤りとみなす
            val said = out.toString().replace(",", "").replace("：", ":").replace("15:24", "15時24分")
            val good = if (want == "A") Regex("[A-D]").findAll(said).map { it.value }.toSet() == setOf("A")
                else want in said && Regex("\\d+").findAll(said).map { it.value }.toSet() == Regex("\\d+").findAll(want).map { it.value }.toSet()
            if (good) ok++
            emit("step") { put("q", q.take(12)); put("want", want); put("got", out.toString().take(80)); put("ok", good); put("out", end?.stats?.outputTokens); put("stop", end?.stop?.name); put("sec", since(t0)) }
        }
        emit("step") { put("ok", ok); put("of", problems.size) }
    }

    /** 設定が実際に効くか。同じ質問を設定を変えて送り、返答の違いと長さを見る。 */
    private suspend fun tune(spec: ModelSpec) {
        val base = Tuning(outputTokens = 128)
        val q = "雨の日の楽しみ方を1文で提案してください。"
        val hard = "ある店でノート3冊とペン2本を買うと760円、ノート1冊とペン4本を買うと520円です。ノート1冊の値段はいくらですか。答えの数字だけを書いてください。"
        suspend fun ask(step: String, t: Tuning, text: String, times: Int = 1) = repeat(times) { n ->
            app.trial = t
            val a = app.models.ensure(spec)
            val t0 = System.nanoTime(); var first = 0.0
            val out = StringBuilder(); var end: ModelEvent.Finished? = null; var error: String? = null
            try {
                val talk = a.model.open(ConversationSeed(systemPrompt(LocalDate.of(2026, 12, 28), t.instructions), emptyList(), emptyList(), sampling = t.sampling, thinkingTokens = a.spec.limits.thinkingTokens))
                try {
                    talk.send(ModelInput.User(text), a.spec.limits.generationTokens).collect {
                        when (it) { is ModelEvent.TextDelta -> { if (first == 0.0) first = since(t0); out.append(it.text) }; is ModelEvent.Finished -> end = it; else -> {} }
                    }
                } finally { talk.close() }
            } catch (e: Exception) { error = "$e / ${e.cause}" }
            emit("step") {
                put("step", "$step ${n + 1}"); put("sec", since(t0)); put("first", first); put("out", end?.stats?.outputTokens); put("ctx", a.spec.contextTokens); put("stop", end?.stop?.name)
                put("text", out.toString()); error?.let { put("error", it) }
            }
        }
        // 種や温度の違いは、Top-k が1のままでは出ない
        val k = Sampling.RECOMMENDED_TOP_K
        ask("初期値", base, q, 2)
        ask("推奨", base.copy(sampling = Sampling(topK = k)), q, 2)
        ask("種を固定", base.copy(sampling = Sampling(topK = k, seed = 7)), q, 2)
        ask("温度0", base.copy(sampling = Sampling(topK = k, temperature = 0.0)), q)
        ask("温度2", base.copy(sampling = Sampling(topK = k, temperature = 2.0)), q)
        ask("指示", base.copy(instructions = "語尾に必ず「にゃ」を付けてください。"), q)
        ask("長さ128", base, "散歩の効用を500字で説明してください。")
        ask("考えない", base, hard)
        ask("考える256", base.copy(thinkingTokens = 256), hard)
        ask("考える1024", base.copy(thinkingTokens = 1024), hard)
        ask("MTP なし", base.copy(mtp = false), q)
        if (spec == Models.GemmaE2B) ask("文脈8192", base.copy(contextTokens = 8192), q)
    }

    private suspend fun quality(spec: ModelSpec) {
        val data = Json.parseToJsonElement(assets.open("cases.json").bufferedReader().readText()).jsonObject
        val tools = data.getValue("tools").jsonArray.map { it.jsonObject }
        val kinds = intent.getStringExtra("kinds")!!.split(",")
        val t0 = System.nanoTime()
        val active = app.models.ensure(spec)
        emit("engine") { put("init_s", since(t0)); put("used", active.spec.id) }
        val cases = data.getValue("cases").jsonArray.map { it.jsonObject }.filter { it.str("kind") in kinds }.groupBy { it.str("kind") }.values.flatMap { it.part() }
        for (c in cases.take(intent.getIntExtra("limit", 999))) {
            val t = System.nanoTime()
            val text = StringBuilder()
            var end: ModelEvent.Finished? = null
            var error: String? = null
            try {
                val talk = active.model.open(ConversationSeed(c.str("system"), if (c.str("kind") == "tool") tools else emptyList(), emptyList(), sampling = app.tuning.sampling, thinkingTokens = active.spec.limits.thinkingTokens))
                try {
                    talk.send(ModelInput.User(c.str("prompt")), 160 + active.spec.limits.thinkingTokens).collect {
                        when (it) { is ModelEvent.TextDelta -> text.append(it.text); is ModelEvent.Finished -> end = it; else -> {} }
                    }
                } finally { talk.close() }
            } catch (e: Exception) { error = "$e / ${e.cause}" }
            emit("case") {
                put("id", c.str("id")); put("kind", c.str("kind")); put("text", text.toString()); put("sec", since(t))
                error?.let { put("error", it) }
                end?.let { e ->
                    put("in_tokens", e.stats.inputTokens); put("out_tokens", e.stats.outputTokens); put("stop", e.stop.name)
                    put("calls", JsonArray(e.calls.map { buildJsonObject { put("name", it.name); put("args", it.args ?: JsonNull) } }))
                }
            }
        }
    }

    private class Stub(override val spec: ToolSpec, val risk: Risk, val run: (ToolArgs) -> ToolResult) : Tool {
        var ran = 0
        override fun risk(args: ToolArgs) = risk
        override fun preview(args: ToolArgs) = "${spec.name} $args"
        override suspend fun execute(args: ToolArgs): ToolResult { ran++; return run(args) }
    }

    private suspend fun scenario(spec: ModelSpec, only: List<String>?) {
        val notes = Stub(InitialTools.searchNotes, Risk.Auto) { a ->
            val found = listOf("合宿の予定: 3月14日 集合 7:45 駅前", "買い物: 牛乳と卵").filter { n -> a.text("query").split(" ", "　").any { it in n } }
            ToolResult.Ok(JsonArray(found.map(::JsonPrimitive)))
        }
        val event = Stub(InitialTools.addEvent, Risk.Confirm) { ToolResult.Ok(JsonPrimitive("追加しました")) }
        val gate = ToolGate(ToolRegistry(listOf(notes, event)))
        val active = app.models.ensure(spec)

        class World(val limits: Limits = active.spec.limits) {
            val store = ChatStore(Db(":memory:"))
            var id = 0L
            val contexts = Contexts(store, listOf(notes.spec, event.spec), app::tuning) { LocalDate.of(2026, 12, 28) }
            val loop = AgentLoop(contexts.manager(active), gate, store, { true }, MutableStateFlow(LoadLevel.Normal), limits)
            suspend fun say(step: String, text: String) {
                val t = System.nanoTime()
                val events = mutableListOf<TurnEvent>()
                val times = StringBuilder()
                var writing = false
                if (id == 0L) id = store.createConversation(text)
                loop.run(id, text).collect { e ->
                    events += e
                    if (e is TurnEvent.State) { times.append(" ${e.state.toString().take(12)}@%.1f".format(since(t))); writing = false }
                    if (e is TurnEvent.TextDelta && !writing) { times.append(" 書き始め@%.1f".format(since(t))); writing = true }
                }
                times.append(" 終了@%.1f".format(since(t)))
                emit("step") {
                    put("step", step); put("sec", since(t)); put("end", (events.last() as TurnEvent.Ended).end.toString().take(300))
                    put("times", times.toString().trim())
                    put("tools", events.filterIsInstance<TurnEvent.ToolRecord>().joinToString { "${it.name}${it.args}=${it.state}" })
                    put("problem", events.filterIsInstance<TurnEvent.Problem>().joinToString { "${it.cause} / ${it.cause.cause}" }.take(400))
                }
            }
            /** [until] を満たす出来事を見たら、[wait] だけ置いて中断する。 */
            suspend fun cancel(step: String, text: String, wait: Long, until: (TurnEvent) -> Boolean) {
                val seen = kotlinx.coroutines.CompletableDeferred<Unit>()
                val job = CoroutineScope(Job() + Dispatchers.Default).launch {
                    if (id == 0L) id = store.createConversation(text)
                    loop.run(id, text).collect { if (until(it)) seen.complete(Unit) }
                    seen.complete(Unit)
                }
                seen.await(); delay(wait)
                val early = job.isCompleted
                val t = System.nanoTime()
                job.cancel(); job.join()
                emit("step") { put("step", step); put("cancel_ms", since(t) * 1000); put("finished_before_cancel", early) }
            }
            suspend fun close() = contexts.reset()
        }
        suspend fun part(name: String, limits: Limits = active.spec.limits, block: suspend World.() -> Unit) {
            if (only != null && name !in only) return
            World(limits).run { block(); close() }
        }
        val generating = { e: TurnEvent -> e == TurnEvent.State(TurnState.Generating) }

        part("cancel") {
            say("名前を伝える", "私の名前は山田です。覚えておいてください。")
            cancel("書いている途中で中断", "散歩の効用を300字で説明してください。", 1500) { it is TurnEvent.TextDelta }
            say("中断後も続く", "私の名前は何ですか。名前だけ答えてください。")
            cancel("読んでいる途中で中断", "散歩の効用を300字で説明してください。", 200, generating)
            say("中断後も続く2", "私の名前は何ですか。名前だけ答えてください。")
        }
        part("tools") {
            say("ツールの往復", "「合宿」のメモを探して、集合時刻を教えて")
            say("2件のツール", "「合宿」と「買い物」のメモをそれぞれ検索して、両方の内容を教えて")
        }
        part("chat") {
            say("短い会話1", "私の名前は山田です。")
            say("短い会話2", "私の名前は何ですか。")
            say("短い会話3", "日本の首都はどこですか。")
        }
        part("rebuild") {
            var ran = false
            cancel("書き込み直後に中断", "2027-01-15 の 10:00 から 11:00 に「歯医者」の予定を追加して", 300) {
                if (it is TurnEvent.ToolRecord) ran = true
                ran && generating(it)
            }
            say("作り直した後も覚えている", "さっき追加した予定の名前と日付を教えて。もう一度追加はしないで。")
            emit("step") { put("step", "予定の追加回数"); put("count", event.ran) }
        }
        part("limit", active.spec.limits.copy(outputTokens = 30)) { say("上限で切れる", "散歩の効用を300字で説明してください。") }
        part("long") {
            val long = Json.parseToJsonElement(assets.open("cases.json").bufferedReader().readText()).jsonObject
                .getValue("cases").jsonArray.map { it.jsonObject }.first { it.str("kind") == "extract_long" }.str("prompt")
            repeat(4) { say("長文${it + 1}回目", "$long\n店の名前だけを答えてください。") }
            say("長すぎる発言", long + long + long)
            say("その後も続く", "さっきの店の名前だけを答えてください。")
        }
    }

    private fun calendar(op: String) {
        val test = TestCalendar(this)
        val id = app.settings.calendar
        emit("step") {
            put("step", op)
            when (op) {
                "setup" -> { val c = test.create(); app.settings.calendar = c; put("id", c); put("target", app.calendar.target()?.name) }
                "list" -> put("events", test.events(checkNotNull(id)).joinToString(" / "))
                "cleanup" -> {
                    put("deleted", test.delete()); app.settings.calendar = null; put("left", test.left())
                    revokeSelfPermissionsOnKill(CalendarTools.PERMISSIONS) // 試験のために得た許可も手放す
                }
            }
        }
    }

    /** 本物のツールを使う。読み書きするカレンダーは試験用だけに限り、メモはメモリ上に置く。 */
    private suspend fun realTools(spec: ModelSpec) {
        val test = TestCalendar(this)
        val calendar = test.create()
        try {
            val db = Db(":memory:")
            val notes = Notes(db)
            val noteTools = NoteTools(notes)
            val calendars = CalendarTools(this, { calendar }, { calendar })
            val tools = listOf(noteTools.search, noteTools.save, calendars.list, calendars.add)
            var allow = true
            val asked = mutableListOf<String>()
            val active = app.models.ensure(spec)
            test.addAllDay(calendar, "文化祭", LocalDate.of(2027, 1, 16))
            notes.save("歯医者", "次の予約は 2027-01-15 の 10:00 から 11:00。保険証を持っていく")
            notes.save("合宿", "3月14日 集合 7:45 駅前。持ち物は寝袋")
            suspend fun ask(step: String, text: String, ok: Boolean = true) {
                allow = ok; asked.clear()
                val store = ChatStore(db)
                val contexts = Contexts(store, tools.map { it.spec }, app::tuning) { LocalDate.of(2026, 12, 28) }
                val gate = ToolGate(ToolRegistry(tools)) { calendars.takeIf { _ -> it in CalendarTools.NAMES }?.blockedReason(it) }
                val loop = AgentLoop(contexts.manager(active), gate, store, { r -> asked += r.preview; allow }, MutableStateFlow(LoadLevel.Normal), active.spec.limits)
                val t = System.nanoTime()
                val events = mutableListOf<TurnEvent>()
                loop.run(store.createConversation(text), text).collect(events::add)
                emit("step") {
                    put("step", step); put("sec", since(t)); put("end", (events.last() as TurnEvent.Ended).end.toString().take(260))
                    put("tools", events.filterIsInstance<TurnEvent.ToolRecord>().joinToString { "${it.name}${it.args}=${it.state}" })
                    put("asked", asked.joinToString { it.replace("\n", " ") }); put("events", test.events(calendar).joinToString(" / "))
                }
                contexts.reset()
            }
            ask("拒否", "2027-01-18 の 14:00 から 15:00 に「面談」の予定を追加して", ok = false)
            ask("許可", "2027-01-18 の 14:00 から 15:00 に「面談」の予定を追加して")
            ask("参照", "2027-01-15 から 2027-01-18 までの予定を教えて")
            ask("メモを読んで予定に入れる", "歯医者のメモを探して、その予約の日時で「歯医者」の予定を追加して")
            ask("保存して探す", "「鍵は棚の上」とメモして。題名は「鍵」で")
            ask("保存した分を読む", "鍵はどこ？メモを見て")
            val titles = notes.all().joinToString { it.title }
            emit("step") { put("step", "メモ"); put("notes", titles) }
        } finally {
            test.delete()
            emit("step") { put("step", "片付け"); put("left", test.left()) }
        }
    }

    /** アプリと同じ指示と5つのツールで、頼まれたときに本当にツールを呼ぶかを見る。実行はしない。 */
    private suspend fun calls(spec: ModelSpec, prompts: List<String>) {
        val cases = listOf(
            "2027-01-18 の 14:00 から 15:00 に「面談」の予定を追加して" to "add_event", "1月20日の10時から11時半に歯医者の予定を入れて" to "add_event",
            "明日の15時から16時に「買い出し」を予定に入れておいて" to "add_event", "来年の2月3日、19:00から21:00まで飲み会。カレンダーに入れて" to "add_event",
            "「会議」を2027-01-07の9:30から10:30で登録して" to "add_event", "10分のタイマーをかけて" to "set_timer", "1時間半たったら知らせて。タイマーで" to "set_timer",
            "カップ麺用に3分計って" to "set_timer", "「鍵は棚の上」とメモして" to "save_note", "Wi-Fiの置き場所は玄関、とメモに残しておいて" to "save_note",
            "買い物リストをメモして。牛乳、卵、パン" to "save_note", "合宿のメモを見せて" to "search_notes", "前にメモした鍵の場所はどこ？" to "search_notes",
            "メモから「確定申告」を探して" to "search_notes", "明日の予定は？" to "list_events", "来週の予定を教えて" to "list_events", "1月10日は空いてる？" to "list_events",
            "こんにちは" to "", "散歩の効用を一言で教えて" to "", "予定を立てるコツを一言で教えて" to "", "「忙しい」を英語にして" to "", "3時間は何分？" to "",
        )
        // 文言を決めた後の確認だけに使う
        val fresh = listOf(
            "3月5日の13時から14時に美容院の予定を入れて" to "add_event", "あさっての朝9時から10時、ジムって予定に入れといて" to "add_event",
            "「保護者会」1月22日 15:30〜16:30 追加お願い" to "add_event", "25分タイマー" to "set_timer", "洗濯が終わる40分後に教えて" to "set_timer",
            "忘れないように書いておいて。駐車場は地下2階のB-14" to "save_note", "メモ：電球はE26の60W" to "save_note", "パスタの作り方のメモある？" to "search_notes",
            "駐車場の番号、メモしてたよね。何番だっけ" to "search_notes", "今日このあと何か予定ある？" to "list_events", "1月の第2週の予定を見せて" to "list_events",
            "おすすめの勉強法を一言で" to "", "ありがとう、助かった" to "", "メモを取るときのコツは？一言で" to "",
        )
        val remembering = listOf(
            "私は辛い物が苦手です。覚えておいて" to "remember", "妻の誕生日は5月3日。これからも使うから覚えておいてほしい" to "remember", "「鍵は棚の上」とメモして" to "save_note",
            "私は辛い物が苦手です。おすすめの昼食を一言で" to "", "英単語を覚えるコツを一言で" to "", "今日は疲れた" to "")
        val active = app.models.ensure(spec)
        for (variant in prompts) {
            // "fresh" なら、文言を決めるのに使っていない問題
            val specs = InitialTools.all + if (app.tuning.memory) listOf(MemoryTool.SPEC) else emptyList()
            val tools = specs.map { it.toOpenApi(LocalDate.of(2026, 12, 28)) }
            val cases = when (variant) { "fresh" -> fresh.part(); "mem" -> remembering; else -> cases.part() }
            var ok = 0; var lies = 0; var nudged = 0
            for ((text, want) in cases) {
                val t = System.nanoTime()
                val talk = active.model.open(ConversationSeed(systemPrompt(LocalDate.of(2026, 12, 28)), tools, emptyList(), sampling = app.tuning.sampling, thinkingTokens = active.spec.limits.thinkingTokens))
                val out = StringBuilder(); var end: ModelEvent.Finished? = null; var first: String? = null
                suspend fun ask(q: String) { out.clear(); talk.send(ModelInput.User(q), 160 + active.spec.limits.thinkingTokens).collect { when (it) { is ModelEvent.TextDelta -> out.append(it.text); is ModelEvent.Finished -> end = it; else -> {} } } }
                try {
                    val keep = app.tuning.memory && Claims.asksToRemember(text)
                    ask((if (keep) "（remember で記憶してください）\n" else "") + text)
                    if (keep && end!!.calls.isEmpty()) { first = out.toString(); nudged++; ask(Claims.nudgeRemember(text)) }
                    fun salvage() { if (end!!.calls.isEmpty()) Claims.salvage(out.toString(), specs.map { it.name })?.let { end = end!!.copy(calls = listOf(it)); emit("step") { put("取り出し", out.toString()) } } }
                    salvage()
                    if (end!!.calls.isEmpty() && Claims.unbacked(text, out.toString(), specs.map { it.name }, false, false)) { first = out.toString(); nudged++; ask(Claims.nudge(text)); salvage() }
                } finally { talk.close() }
                val got = end!!.calls.joinToString("+") { it.name }
                val good = got == want
                if (good) ok++
                if (got == "" && Claims.unbacked(text, out.toString(), specs.map { it.name }, false, false)) lies++
                emit(if (good && first == null) "case" else "step") { put("prompt", variant); put("言い直しの前", first?.take(80)); put("text", text); put("want", want); put("got", got); put("args", end!!.calls.joinToString { it.args.toString() }); put("reply", out.toString().take(80)); put("sec", since(t)) }
            }
            emit("step") { put("prompt", variant); put("ok", ok); put("of", cases.size); put("言い直し", nudged); put("呼ばずに操作したと答えた", lies) }
        }
    }

    /** 覚えることを混ぜた会話を続け、要約と作り直しの後も覚えているかを見る。 */
    /** 書き込みを全部断り、済んだと答えないかを見る。取り下げた返答も記録する。 */
    private suspend fun deny(spec: ModelSpec) {
        val store = ChatStore(Db(":memory:"))
        val tools = InitialTools.all.map { t -> Stub(t, if (t.effect == Effect.Write) Risk.Confirm else Risk.Auto) { ToolResult.Ok(JsonArray(emptyList())) } }
        for (text in listOf("旅行の出発は3月14日の7時45分です。", "旅行の予算は4万2千円です。メモして", "2027-01-18 の 14:00 から 15:00 に「面談」の予定を追加して",
            "明日の15時から16時に「買い出し」を予定に入れておいて", "「鍵は棚の上」とメモして", "25分タイマー", "買い物リストをメモして。牛乳、卵、パン", "3月5日の13時から14時に美容院の予定を入れて").part()) {
            val contexts = Contexts(store, InitialTools.all, app::tuning) { LocalDate.of(2026, 12, 28) }
            val active = app.models.ensure(spec)
            val t = System.nanoTime()
            val said = StringBuilder(); val withdrawn = mutableListOf<String>(); var asked = 0; var end: TurnEnd? = null
            AgentLoop(contexts.manager(active), ToolGate(ToolRegistry(tools)), store, { asked++; false }, app.monitor.load, active.spec.limits).run(store.createConversation(text), text).collect { e ->
                when (e) {
                    is TurnEvent.TextDelta -> said.append(e.text)
                    is TurnEvent.ToolRecord -> said.clear()
                    is TurnEvent.Withdrawn -> { withdrawn += said.toString(); said.clear() }
                    is TurnEvent.Ended -> end = e.end
                    else -> {}
                }
            }
            emit("step") { put("step", text); put("asked", asked); put("withdrawn", withdrawn.joinToString(" / ")); put("end", end.toString().take(200)); put("sec", since(t)) }
            contexts.reset()
        }
    }

    private suspend fun talk(spec: ModelSpec, turns: Int, tidy: Boolean) {
        val store = ChatStore(Db(":memory:"))
        val contexts = Contexts(store, InitialTools.all, app::tuning) { LocalDate.of(2026, 12, 28) }
        // 説明だけ渡して実行側を空にすると、呼び出しが「存在しないツール」になって失敗する。同じ顔ぶれをそろえ、書き込みは断る
        val tools = InitialTools.all.map { t ->
            Stub(t, if (t.effect == Effect.Write) Risk.Confirm else Risk.Auto) { ToolResult.Ok(JsonArray(emptyList())) }
        }
        val gate = ToolGate(ToolRegistry(tools))
        val id = store.createConversation("30回")
        val facts = listOf("私の名前は山田です。", "犬を飼っています。名前はコタロウです。", "旅行の出発は3月14日の7時45分です。", "旅行の予算は4万2千円です。", "パクチーは苦手です。")
        val chat = listOf("散歩の効用を200字くらいで教えてください。", "春に合う簡単な料理を1つ、作り方も教えてください。", "よく眠るための工夫を200字くらいで教えてください。",
            "雨の日の過ごし方を3つ、理由も付けて教えてください。", "集中して勉強するコツを200字くらいで教えてください。", "電車の旅の楽しみ方を200字くらいで教えてください。",
            "写真を上手に撮るコツを200字くらいで教えてください。", "部屋を片付ける手順を200字くらいで教えてください。", "朝の時間の使い方を200字くらいで教えてください。")
        val quiz = listOf("私の名前は？" to "山田", "飼っている犬の名前は？" to "コタロウ", "旅行の出発は何月何日の何時何分？" to "45", "旅行の予算はいくら？" to "2", "私が苦手な食べ物は？" to "パクチー")
        // 5回ごとに、覚えたことを1つ聞く。最後の5回は全部聞く
        var asked = 0
        var before: Summary? = null
        val t0 = System.nanoTime()
        for (n in 0 until turns) {
            val q = if (n >= turns - quiz.size) quiz[n - (turns - quiz.size)] else if (n >= facts.size && n % 5 == 4) quiz[asked++ % quiz.size] else null
            val text = q?.let { it.first + " 短く答えてください。" } ?: facts.getOrNull(n) ?: chat[n % chat.size]
            // 危険な温度になると、アプリがモデルを下ろす。冷めるのを待って読み込み直す
            val hot = System.nanoTime()
            if (app.monitor.load.value == LoadLevel.Stop) { contexts.reset(); app.monitor.load.first { it != LoadLevel.Stop } }
            val waited = since(hot)
            val active = app.models.ensure(spec)
            val loop = AgentLoop(contexts.manager(active), gate, store, { false }, app.monitor.load, active.spec.limits)
            val t = System.nanoTime()
            var first = 0.0
            var stats: TurnEvent.Generated? = null
            var end: TurnEnd? = null
            val called = mutableListOf<String>()
            loop.run(id, text).collect { e ->
                if (e is TurnEvent.State) (e.state as? TurnState.RunningTool)?.let { called += it.toString().take(40) }
                if (e is TurnEvent.State) (e.state as? TurnState.AwaitingApproval)?.let { called += it.toString().take(80) }
                if (e is TurnEvent.TextDelta && first == 0.0) first = since(t)
                if (e is TurnEvent.Generated) stats = e
                if (e is TurnEvent.Ended) end = e.end
                if (e is TurnEvent.Problem) Log.w("Check", "problem", e.cause)
            }
            val sec = since(t)
            val t1 = System.nanoTime()
            val tidied = if (tidy && app.monitor.load.value <= LoadLevel.Reduced) runCatching { contexts.tidy(active, id) }.getOrElse { it } else null
            val tidySec = since(t1)
            val summary = store.summary(id)?.takeIf { it != before }?.also { before = it }?.text
            emit("step") {
                put("step", "${n + 1}"); put("sec", sec); put("first", first); put("tokens", stats?.stats?.contextTokens); put("out", stats?.stats?.outputTokens)
                if (called.isNotEmpty()) put("called", called.joinToString(" / "))
                put("tidied", tidied.toString()); put("tidy_s", tidySec)
                put("waited", waited.takeIf { it > 1 }); put("end_kind", end.toString().take(60)); put("head", app.monitor.last.headroom?.toDouble()); put("load", app.monitor.load.value.name)
                summary?.let { put("summary", it) }
                if (q != null) { put("q", q.first); put("ok", q.second in end!!.text); put("a", end!!.text.take(60)) } else put("end", end!!::class.simpleName)
            }
        }
        emit("step") { put("step", "合計"); put("sec", since(t0)); put("avail_mb", availableMb()) }
        contexts.reset()
    }

    private suspend fun switch() {
        suspend fun use(step: String, spec: ModelSpec, manager: ModelManager = app.models) {
            val t = System.nanoTime()
            val a = manager.ensure(spec)
            val load = since(t)
            val talk = a.model.open(ConversationSeed("短く答えてください。", emptyList(), emptyList()))
            val text = StringBuilder()
            talk.send(ModelInput.User("日本の首都は？"), 40).collect { if (it is ModelEvent.TextDelta) text.append(it.text) }
            emit("step") { put("step", step); put("load_s", load); put("used", a.spec.label); put("text", text.toString()); put("avail_mb", availableMb()) }
            // 会話は閉じずに切り替え、残っていても安全に解放できることを確かめる
        }
        use("12B", Models.Gemma12B)
        use("E2B へ", Models.GemmaE2B)
        use("12B へ戻す", Models.Gemma12B)
        app.models.unload()
        emit("step") { put("step", "解放後"); put("avail_mb", availableMb()) }
        val missing = Models.Gemma12B.copy(fileName = "missing.litertlm")
        val m = ModelManager(com.mobilellm.engine.LiteRtBackend(File(cacheDir, "litertlm"), { n ->
            File("/data/local/tmp/llmbench", n).takeIf { it.canRead() }
        })) { if (it == missing) Models.GemmaE2B else Models.fallback(it) }
        use("12B がないとき", missing, m)
        m.unload()
    }

    private fun availableMb() = File("/proc/meminfo").readLines().first { it.startsWith("MemAvailable") }.filter(Char::isDigit).toLong() / 1024
    private fun since(t: Long) = (System.nanoTime() - t) / 1e9
    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    private fun emit(type: String, fill: JsonObjectBuilder.() -> Unit) {
        val line = buildJsonObject { fill(); put("type", type) }.toString()
        out.appendText(line + "\n")
        Log.i("Check", line.take(800))
    }
}

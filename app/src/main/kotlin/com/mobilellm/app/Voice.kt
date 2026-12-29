package com.mobilellm.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow

/** 読み上げと音声入力。どちらも端末の中だけで動くものに限り、声や文章を外へ送らない。 */
class Voice(private val context: Context) {
    /** 読み上げている依頼の番号。 */
    val speaking = MutableStateFlow<Long?>(null)
    val listening = MutableStateFlow(false)

    private var tts: TextToSpeech? = null
    private var ready = false

    /** もう一度押したら止める。[fail] には、利用者に見せる理由を渡す。 */
    fun speak(id: Long, text: String, fail: (String) -> Unit) {
        if (speaking.value == id) return hush()
        hush()
        speaking.value = id
        val engine = tts
        if (engine != null && ready) return say(engine, id, text, fail)
        engine?.shutdown()
        tts = TextToSpeech(context) { status ->
            val t = tts
            if (status != TextToSpeech.SUCCESS || t == null) { speaking.value = null; fail("読み上げの機能を使えませんでした。"); return@TextToSpeech }
            ready = true
            if (speaking.value == id) say(t, id, text, fail)
        }
    }

    private fun say(t: TextToSpeech, id: Long, text: String, fail: (String) -> Unit) {
        val voice = t.voices.orEmpty().filter { it.locale.language == "ja" && !it.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }.maxByOrNull { it.quality }
        if (voice == null) { speaking.value = null; return fail("端末の中だけで動く日本語の声がありません。端末の設定の「テキスト読み上げ」で、日本語の音声データを入れてください。") }
        t.voice = voice
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(u: String) {}
            override fun onDone(u: String) { if (u == "$id/end") speaking.compareAndSet(id, null) }
            @Deprecated("Deprecated in Java") override fun onError(u: String) { speaking.compareAndSet(id, null) }
        })
        // 1度に渡せる長さに上限があるので、文の切れ目で分ける
        val parts = split(text, minOf(TextToSpeech.getMaxSpeechInputLength(), 500))
        if (parts.isEmpty()) { speaking.value = null; return }
        parts.forEachIndexed { i, p -> t.speak(p, TextToSpeech.QUEUE_ADD, null, if (i == parts.lastIndex) "$id/end" else "$id/$i") }
    }

    fun hush() { speaking.value = null; tts?.stop() }

    private var recognizer: SpeechRecognizer? = null

    /** [text] には、聞き取った文が途中から何度も届く。 [need] は、日本語のデータを入れれば使えるときに呼ぶ。 */
    fun listen(text: (String) -> Unit, need: (download: () -> Unit) -> Unit, fail: (String) -> Unit) {
        if (listening.value) return stopListening()
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return fail(UNAVAILABLE)
        hush()
        val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(context).also { recognizer = it }
        val ask = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP").putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true).putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        listening.value = true
        r.checkRecognitionSupport(ask, context.mainExecutor, object : RecognitionSupportCallback {
            override fun onSupportResult(s: RecognitionSupport) {
                if (recognizer !== r) return
                fun List<String>.japanese() = any { Locale.forLanguageTag(it.replace('_', '-')).language == "ja" }
                when {
                    s.installedOnDeviceLanguages.japanese() -> start(r, ask, text, fail)
                    s.supportedOnDeviceLanguages.japanese() -> { release(r); need { SpeechRecognizer.createOnDeviceSpeechRecognizer(context).let { d -> d.triggerModelDownload(ask); d.destroy() } } }
                    s.pendingOnDeviceLanguages.japanese() -> { release(r); fail("日本語の音声データを取得しています。終わってから使ってください。") }
                    else -> { release(r); fail(UNAVAILABLE) }
                }
            }
            override fun onError(error: Int) { if (recognizer === r) { release(r); fail("$UNAVAILABLE（$error）") } }
        })
    }

    private fun start(r: SpeechRecognizer, ask: Intent, text: (String) -> Unit, fail: (String) -> Unit) {
        r.setRecognitionListener(object : RecognitionListener {
            private fun heard(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let(text)
            override fun onResults(results: Bundle?) { heard(results); release(r) }
            override fun onPartialResults(partial: Bundle?) { heard(partial) }
            override fun onError(error: Int) {
                release(r)
                if (error !in setOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_CLIENT)) fail("聞き取れませんでした。（$error）")
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(ask)
    }

    /** 話し終わったことにする。最後の聞き取りの結果は、この後に届く。 */
    fun stopListening() { recognizer?.stopListening() }
    fun cancel() { recognizer?.let { it.cancel(); release(it) }; hush() }
    private fun release(r: SpeechRecognizer) { if (recognizer === r) { recognizer = null; listening.value = false }; r.destroy() }

    companion object {
        private const val UNAVAILABLE = "この端末には、端末の中だけで動く日本語の音声入力がありません。キーボードの音声入力を使ってください。"

        fun split(text: String, max: Int): List<String> {
            val out = ArrayList<String>(); val now = StringBuilder()
            for (s in text.split(Regex("(?<=[。！？!?\n])")).flatMap { it.chunked(max) }) {
                if (now.length + s.length > max) { out += now.toString(); now.clear() }
                now.append(s)
            }
            out += now.toString()
            return out.filter { it.isNotBlank() }
        }
    }
}

package com.mobilellm.app

import android.content.Context
import com.mobilellm.core.ModelSpec
import com.mobilellm.core.Models
import com.mobilellm.core.Sampling
import com.mobilellm.core.Tuning
import com.mobilellm.web.Provider

class Settings(context: Context, private val find: (String?) -> ModelSpec?) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun enabled(tool: String) = prefs.getBoolean("tool_$tool", true)
    fun setEnabled(tool: String, on: Boolean) = prefs.edit().putBoolean("tool_$tool", on).apply()

    /** 予定を追加するカレンダー。null なら、端末の主なカレンダーを使う。 */
    var calendar: Long?
        get() = prefs.getLong("calendar", -1).takeIf { it >= 0 }
        set(v) = prefs.edit().putLong("calendar", v ?: -1).apply()

    var wanted: ModelSpec
        get() = find(prefs.getString("wanted", null)) ?: Models.Gemma12B
        set(v) = prefs.edit().putString("wanted", v.id).apply()

    /** 返答の作り方。保存した値が読めなければ、初期値に戻す。 */
    var tuning: Tuning
        get() = Tuning().let { d ->
            runCatching {
                Tuning(
                    Sampling(prefs.getInt("top_k", -1).takeIf { it > 0 }, prefs.getInt("top_p", -1).let { if (it < 0) d.sampling.topP else it / 100.0 },
                        prefs.getInt("temperature", -1).let { if (it < 0) d.sampling.temperature else it / 100.0 }, prefs.getInt("seed", -1).takeIf { it >= 0 }),
                    prefs.getInt("thinking", d.thinkingTokens), prefs.getInt("output", d.outputTokens), prefs.getInt("context", d.contextTokens),
                    prefs.getBoolean("mtp", d.mtp), prefs.getString("instructions", null) ?: d.instructions,
                    prefs.getBoolean("deep", d.deep), prefs.getInt("reviews", d.reviews), prefs.getBoolean("web", d.web), prefs.getBoolean("memory", d.memory),
                )
            }.getOrDefault(d)
        }
        // 触っていない値は書かない。後で初期値を直したときに、その値が使われるようにする
        set(v) = prefs.edit().apply {
            val d = Tuning()
            fun int(key: String, value: Int?, default: Int?) { if (value == null || value == default) remove(key) else putInt(key, value) }
            fun hundredths(x: Double) = Math.round(x * 100).toInt()
            int("top_k", v.sampling.topK, d.sampling.topK); int("top_p", hundredths(v.sampling.topP), hundredths(d.sampling.topP))
            int("temperature", hundredths(v.sampling.temperature), hundredths(d.sampling.temperature)); int("seed", v.sampling.seed, null)
            int("thinking", v.thinkingTokens, d.thinkingTokens); int("output", v.outputTokens, d.outputTokens); int("context", v.contextTokens, d.contextTokens)
            int("reviews", v.reviews, d.reviews); putBoolean("deep", v.deep); putBoolean("web", v.web); putBoolean("memory", v.memory)
            if (v.mtp == d.mtp) remove("mtp") else putBoolean("mtp", v.mtp)
            if (v.instructions == d.instructions) remove("instructions") else putString("instructions", v.instructions)
        }.apply()

    /** Web を使うと何が外へ送られるかを、1度説明したか。 */
    var explainedWeb: Boolean
        get() = prefs.getString("explained_search", null) == (search?.name ?: AUTO)
        set(v) = prefs.edit().putString("explained_search", if (v) search?.name ?: AUTO else null).apply()

    /** 使う検索サービス。null なら、キーの要らないものを順に試す。前の版で Tavily のキーを入れてあれば、それを使い続ける。 */
    var search: Provider?
        get() = when (val name = prefs.getString("search", null)) {
            null -> Provider.Tavily.takeIf { searchKey(it) != null }
            else -> Provider.entries.firstOrNull { it.name == name }
        }
        set(v) = prefs.edit().putString("search", v?.name ?: AUTO).apply()

    /** 利用者が自分で取得した API キー。SearXNG ならサーバーの URL。 */
    fun searchKey(p: Provider): String? = secret(keyOf(p))

    /** Hugging Face のアクセストークン。同意の要るモデルを取るときだけ要る。 */
    val hubToken: String? get() = secret(HUB)
    fun setHubToken(v: String?) = seal(HUB, v)

    /** null なら消す。暗号化できなければ、何も書かずに false を返す。 */
    fun setSearchKey(p: Provider, v: String?) = seal(keyOf(p), v)
    private fun secret(name: String) = prefs.getString(name, null)?.let(Secrets::open)
    private fun seal(name: String, v: String?): Boolean {
        val sealed = try { v?.let(Secrets::seal) } catch (e: java.security.GeneralSecurityException) { return false } catch (e: java.security.ProviderException) { return false }
        prefs.edit().putString(name, sealed).apply()
        return true
    }
    private fun keyOf(p: Provider) = "sealed_key_${p.name}"

    init {
        // 前の版は、キーをそのまま保存していた
        for (p in Provider.entries) {
            val old = if (p == Provider.Tavily) "search_key" else "search_key_${p.name}"
            val plain = prefs.getString(old, null) ?: continue
            if (plain.isBlank() || setSearchKey(p, plain)) prefs.edit().remove(old).apply()
        }
        // 検索の送り先が変わったら、もう一度説明して確かめるまで使わない
        if (tuning.web && !explainedWeb) tuning = tuning.copy(web = false)
    }

    /** 背後に回ってから、モデルを下ろすまでの分。0 なら、メモリが足りなくなるまで下ろさない。 */
    var keepMinutes: Int
        get() = prefs.getInt("keep_minutes", 5)
        set(v) = prefs.edit().putInt("keep_minutes", v).apply()

    /** 通知を出し続け、そこから話しかけられるようにするか。 */
    var resident: Boolean
        get() = prefs.getBoolean("resident", false)
        set(v) = prefs.edit().putBoolean("resident", v).apply()

    /** 背後で終えた返答の文章を、通知に出すか。 */
    var showReply: Boolean
        get() = prefs.getBoolean("show_reply", false)
        set(v) = prefs.edit().putBoolean("show_reply", v).apply()

    /** 画面の明るさ。UiModeManager の値で、0は端末の設定に合わせる。 */
    var night: Int
        get() = prefs.getInt("night", 0)
        set(v) = prefs.edit().putInt("night", v).apply()

    /** 通知の許可を1度求めたか。断られた後は繰り返さない。 */
    var askedNotifications: Boolean
        get() = prefs.getBoolean("asked_notifications", false)
        set(v) = prefs.edit().putBoolean("asked_notifications", v).apply()

    /** 最後に開いていた会話。 */
    var conversation: Long?
        get() = prefs.getLong("conversation", -1).takeIf { it >= 0 }
        set(v) = prefs.edit().putLong("conversation", v ?: -1).apply()

    /** 送ったが、まだ保存していない発言。読み込み中に落ちても失わないようにする。 */
    var draft: String?
        get() = prefs.getString("draft", null)
        set(v) { prefs.edit().putString("draft", v).commit() }

    /** 読み込み中のモデル。ネイティブ側で落ちると後から書けないので、読み込む前に同期で残す。 */
    var loading: String?
        get() = prefs.getString("loading", null)
        set(v) { prefs.edit().putString("loading", v).commit() }

    private companion object { const val AUTO = "auto"; const val HUB = "sealed_hub_token" }
}

package com.mobilellm.core

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

enum class Compute { Gpu, Cpu }

/** 推論エンジン。ファイルの形式で決まる。 */
enum class EngineKind(val label: String, val extension: String) {
    LiteRt("LiteRT-LM", ".litertlm"),
    LlamaCpp("llama.cpp", ".gguf");

    companion object { fun of(name: String) = entries.firstOrNull { name.endsWith(it.extension, ignoreCase = true) } }
}

data class ModelSpec(
    val id: String,
    val label: String,
    val fileName: String,
    val compute: Compute,
    val mtp: Boolean,
    val limits: Limits,
    val contextTokens: Int = 4096,
    /** 利用者が選べる上限。 */
    val maxContextTokens: Int = 4096,
    /** 利用者が決めていないときの Top-k。 */
    val topK: Int = Sampling.RECOMMENDED_TOP_K,
    /** 画像を読むための部品も読み込む。メモリを余計に使うので、画像を渡すときだけ true にする。 */
    val vision: Boolean = false,
    /** 画像1枚に使うトークン数。0 なら、モデルに任せる。 */
    val imageTokens: Int = IMAGE_TOKENS,
    /** 画像を読む部品が、ファイルに入っているか。 */
    val seesImages: Boolean = true,
    /** ツールを呼べるか。呼べないモデルに説明を渡すと、答えが乱れる。 */
    val tools: Boolean = true,
    /** 答える前に考える機能があるか。 */
    val thinking: Boolean = true,
    /** GPU で読み込めないとき、CPU で動かしてみるか。 */
    val cpuFallback: Boolean = false,
    /** 動かないと分かっている文脈長。選ばれていたら、1つ下の段にする。 */
    val brokenContexts: Set<Int> = emptySet(),
    val engine: EngineKind = EngineKind.LiteRt,
) {
    /** [asked] を超えない範囲で、このモデルが使える文脈長。 */
    fun context(asked: Int): Int {
        var size = minOf(asked, maxContextTokens)
        while (size in brokenContexts) size -= CONTEXT_STEP
        return size
    }

    companion object { const val CONTEXT_STEP = 2048 }
}

object Models {
    /**
     * 文脈長8192では、空きメモリが最小で約0.85GBになる。これより増やすのは試していない。
     * 6144では、少し長い返答を書かせると推論エンジンが「Invalid token id」で止まる（LiteRT-LM 0.21.0）。
     */
    val Gemma12B = ModelSpec("gemma4-12b", "12B", "gemma-4-12B-it.litertlm", Compute.Gpu, true, Limits.Gemma12B, maxContextTokens = 8192, brokenContexts = setOf(6144))
    /** 推奨の Top-k ではツールを呼び忘れることが増えたので、いつも最も確率の高い語を選ぶ。 */
    val GemmaE2B = ModelSpec("gemma4-e2b", "E2B", "gemma-4-E2B-it.litertlm", Compute.Gpu, true, Limits.GemmaE2B, maxContextTokens = 8192, topK = 1)

    /** GPU で読み込めないときだけ使う。CPU では MTP を使うとかえって遅い。 */
    val GemmaE2BCpu = GemmaE2B.copy(id = "gemma4-e2b-cpu", label = "E2B（CPU）", compute = Compute.Cpu, mtp = false, maxContextTokens = 4096)

    /** 読み込めなかったときに、次に試すもの。12B は GPU 専用。 */
    fun fallback(spec: ModelSpec): ModelSpec? = when (spec) {
        Gemma12B -> GemmaE2B
        GemmaE2B -> GemmaE2BCpu
        else -> if (spec.cpuFallback && spec.compute == Compute.Gpu) spec.copy(id = spec.id + "-cpu", label = spec.label + "（CPU）", compute = Compute.Cpu, mtp = false, cpuFallback = false, maxContextTokens = minOf(spec.maxContextTokens, 4096)) else null
    }
}

/** 会話状態を作り直すための材料。これだけで元の会話を再現できる。 */
data class ConversationSeed(
    val system: String, val tools: List<JsonObject>, val messages: List<SeedMessage>,
    /** 作るときに読み終えておく。時間はかかるが、次の返答が早くなる。 */
    val warm: Boolean = false,
    val sampling: Sampling = Sampling(),
    /** 答える前に考える分の上限。0 なら考えない。 */
    val thinkingTokens: Int = 0,
)

sealed interface SeedMessage {
    /** [brief] は、場所が足りないときや画像を読めないときに、代わりに使う短い文。 */
    data class User(val text: String, val images: List<String> = emptyList(), val brief: String? = null) : SeedMessage
    data class Model(val text: String, val calls: List<RawToolCall> = emptyList()) : SeedMessage
    data class Tools(val replies: List<ToolReply>) : SeedMessage
}

/** 推論エンジンの種類ごとの実装。engine モジュールに置く。 */
interface ModelBackend {
    /** 途中では取り消せない。読み込めなければ例外を投げ、使いかけの資源は残さない。 */
    suspend fun load(spec: ModelSpec): LoadedModel
}

/** モデルに合った推論エンジンを選ぶ。 */
class Engines(private val all: Map<EngineKind, ModelBackend>) : ModelBackend {
    override suspend fun load(spec: ModelSpec) = checkNotNull(all[spec.engine]) { "${spec.engine.label} が入っていない" }.load(spec)
}

interface LoadedModel {
    suspend fun open(seed: ConversationSeed): ModelConversation

    /** 開いたままの会話も一緒に閉じる。 */
    suspend fun close()
}

interface ModelConversation {
    /** 最後の生成が終わった時点のトークン数。まだ何も送っていなければ 0。 */
    val tokenCount: Int

    /** 収集をやめると中断し、エンジンが止まるまで待つ。その後、この会話は閉じることしかできない。 */
    fun send(input: ModelInput, outputTokens: Int): Flow<ModelEvent>
    suspend fun close()
}

sealed interface EngineState {
    data object Unloaded : EngineState
    data class Loading(val spec: ModelSpec) : EngineState

    /** [wanted] と [spec] が違えば、予備のモデルで動いている。 */
    data class Ready(val spec: ModelSpec, val wanted: ModelSpec) : EngineState
    data class Failed(val wanted: ModelSpec, val cause: Throwable) : EngineState
}

/** モデルを1つだけ読み込んでおき、読み込めなければ予備に切り替える。 */
class ModelManager(
    private val backend: ModelBackend,
    /** 読み込むときに、利用者の設定を反映する。 */
    private val tune: (ModelSpec) -> ModelSpec = { it },
    private val fallback: (ModelSpec) -> ModelSpec? = Models::fallback,
) {
    /** [spec] は利用者の設定を反映したもの。[base] は反映する前。 */
    class Active(val spec: ModelSpec, val model: LoadedModel, val base: ModelSpec = spec)

    private val lock = Mutex()
    private val unusable = HashMap<ModelSpec, Throwable>()
    private var active: Active? = null
    private val _state = MutableStateFlow<EngineState>(EngineState.Unloaded)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    /**
     * [wanted] か、その予備を使える状態にする。一度読み込めなかったものは、この起動中は試さない。
     * [retry] は、利用者が選び直したとき true にする。
     */
    suspend fun ensure(wanted: ModelSpec, retry: Boolean = false): Active = lock.withLock {
        if (retry) generateSequence(wanted, fallback).forEach(unusable::remove)
        for (spec in generateSequence(wanted, fallback)) {
            if (spec in unusable) continue
            val tuned = tune(spec)
            active?.let {
                // 文脈長と MTP、画像を読めるかは、読み込むときに決まる。ほかの設定だけなら、読み込み直さない
                if (it.base == spec && it.spec.contextTokens == tuned.contextTokens && it.spec.mtp == tuned.mtp && it.spec.vision == tuned.vision) {
                    val now = if (it.spec == tuned) it else Active(tuned, it.model, spec).also { a -> active = a }
                    _state.value = EngineState.Ready(spec, wanted)
                    return@withLock now
                }
            }
            // 2つ同時に載せるとメモリが足りなくなるので、先に解放する
            release()
            _state.value = EngineState.Loading(spec)
            val loaded = withContext(NonCancellable) {
                runCatching { backend.load(tuned) }.onSuccess { active = Active(tuned, it, spec) }
            }
            loaded.onSuccess { _state.value = EngineState.Ready(spec, wanted) }.onFailure { unusable[spec] = it }
            currentCoroutineContext().ensureActive()
            if (loaded.isSuccess) return@withLock checkNotNull(active)
        }
        val cause = unusable.getValue(wanted)
        _state.value = EngineState.Failed(wanted, cause)
        throw ModelException.EngineBroken(cause)
    }

    /** 端末に負荷をかけて落ちたモデルを、この起動中は避ける。 */
    suspend fun avoid(spec: ModelSpec, cause: Throwable) = lock.withLock { unusable[spec] = cause }

    suspend fun unload() = lock.withLock {
        release()
        _state.value = EngineState.Unloaded
    }

    private suspend fun release() {
        val a = active ?: return
        active = null
        withContext(NonCancellable) { a.model.close() }
    }
}

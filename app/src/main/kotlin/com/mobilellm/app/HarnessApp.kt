package com.mobilellm.app

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.os.Bundle
import com.mobilellm.core.AgentLoop
import com.mobilellm.core.Around
import com.mobilellm.core.Memory
import com.mobilellm.core.MemoryTool
import com.mobilellm.core.Compute
import com.mobilellm.core.Contexts
import com.mobilellm.core.EngineKind
import com.mobilellm.core.Engines
import com.mobilellm.core.FileTool
import com.mobilellm.core.InitialTools
import com.mobilellm.core.LoadLevel
import com.mobilellm.core.ModelManager
import com.mobilellm.core.NoteTools
import com.mobilellm.core.ResearchTools
import com.mobilellm.core.ToolGate
import com.mobilellm.core.ToolRegistry
import com.mobilellm.core.Tuning
import com.mobilellm.data.ChatFiles
import com.mobilellm.data.ChatStore
import com.mobilellm.data.Library
import com.mobilellm.data.Db
import com.mobilellm.data.Notes
import com.mobilellm.engine.LiteRtBackend
import com.mobilellm.engine.LlamaCppBackend
import com.mobilellm.models.FileStatus
import com.mobilellm.models.Hub
import com.mobilellm.models.ModelEntry
import com.mobilellm.models.ModelRegistry
import com.mobilellm.models.ModelStore
import com.mobilellm.tools.CalendarTools
import com.mobilellm.tools.TimerTool
import com.mobilellm.web.Chain
import com.mobilellm.web.Http
import com.mobilellm.web.Provider
import com.mobilellm.web.WebTools
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** 部品の組み立て。画面が作り直されても、モデルと会話はここに残る。 */
class HarnessApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** アプリの画面が出ているか。 */
    val visible = MutableStateFlow(false)

    val registry by lazy { ModelRegistry(File(filesDir, "models/own.json")) }
    val settings by lazy { Settings(this, registry::spec) }

    /** 確認用の画面が、利用者の設定を変えずに別の値を試すときだけ入れる。 */
    @Volatile internal var trial: Tuning? = null
    val tuning get() = trial ?: settings.tuning
    val files by lazy { ModelStore(File(filesDir, "models"), token = { settings.hubToken }) }
    val hub by lazy { Hub({ settings.hubToken }) }
    val imports by lazy { files.tidy(); Imports(this) }

    /** 端末のメモリ全体。 */
    val memory by lazy { ActivityManager.MemoryInfo().also { getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem }
    val downloads by lazy { Downloads(this) }
    val models by lazy { ModelManager(Engines(mapOf(
        EngineKind.LiteRt to LiteRtBackend(File(cacheDir, "litertlm"), ::findModel),
        EngineKind.LlamaCpp to LlamaCppBackend(File(applicationInfo.nativeLibraryDir), File(cacheDir, "llama"), ::findModel),
    )), { tuning.apply(it).copy(vision = it.compute == Compute.Gpu && it.seesImages) }) }

    private val db by lazy { Db(getDatabasePath("harness.db").apply { parentFile?.mkdirs() }.path) }
    val store by lazy { ChatStore(db) }
    val notes by lazy { Notes(db) }
    val library by lazy { Library(db) }
    val chatFiles by lazy { ChatFiles(store) }
    val voice by lazy { Voice(this) }

    val calendar by lazy { CalendarTools(this, { settings.calendar }) }
    private val timer by lazy { TimerTool(this) { visible.value } }
    val policy by lazy { AppPolicy(settings, calendar, timer, visible, { tuning.web }) { tuning.memory } }
    val attachments by lazy { Attachments(this) }

    /** 長い結果に使える文字数。文脈長に合わせて増える。包む分として少し残す。 */
    internal fun resultChars() = ResearchTools.RESULT_CHARS * settings.wanted.context(tuning.contextTokens) / 4096
    private val http by lazy { Http() }
    val searchers by lazy { Provider.entries.associateWith { p -> p.open(http) { settings.searchKey(p) } } }
    val web by lazy {
        WebTools(http, Chain { SearchPlan.of(settings.search).map { it.label to searchers.getValue(it) } }, ::resultChars, attachments::pdfText)
    }
    val approvals = ApprovalDesk()

    val chat: ChatController by lazy {
        val noteTools = NoteTools(notes)
        val reader = FileTool(::resultChars, { shelf(chat.state.value.collection?.id) }) { chat.state.value.conversation?.let { store.files(it) }.orEmpty() }
        val gate = ToolGate(ToolRegistry(listOf(noteTools.search, noteTools.save, timer, calendar.list, calendar.add, web.search, web.read, reader, MemoryTool(library))), policy)
        val none = ToolGate(ToolRegistry(emptyList()), policy)
        val contexts = Contexts(store, InitialTools.all + ResearchTools.all + MemoryTool.SPEC, { tuning }, { around() }) { LocalDate.now() }
        ChatController(this, contexts) { active, writer ->
            AgentLoop(contexts.manager(active), if (active.spec.tools) gate else none, writer, approvals, monitor.load, active.spec.limits)
        }
    }

    /** 資料集の中身。 */
    internal suspend fun shelf(collection: Long?) = collection?.let { library.files(it) }.orEmpty().map { it.ref }

    /** いま開いている会話の役割と記憶。推論に使う会話は、いつも画面で開いているものである。 */
    private suspend fun around() = chat.state.value.let { c ->
        val memories = if (tuning.memory) Memory.always(library.memories()) else ""
        Around(listOf(c.assistant?.instructions.orEmpty(), memories).filter { it.isNotBlank() }.joinToString("\n"), (c.collection?.files ?: 0) > 0)
    }

    private val working = MutableStateFlow(false)
    val monitor by lazy {
        DeviceMonitor(this, scope, combine(visible, working) { a, b -> a || b }.stateIn(scope, SharingStarted.Eagerly, false))
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) { if (started++ == 0) shown() }
            override fun onActivityStopped(activity: Activity) { if (--started == 0) hidden() }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        // 危険な温度になったら、依頼はループが止める。その後でモデルも下ろす
        scope.launch { monitor.load.collect { if (it == LoadLevel.Stop) chat.releaseWhenIdle("端末が熱い") } }
    }

    fun setWorking(on: Boolean) { working.value = on }

    private fun shown() {
        visible.value = true
        getSystemService(JobScheduler::class.java).cancel(ReleaseService.ID)
        getSystemService(NotificationManager::class.java).cancel(TurnService.ID_ALERT)
        if (settings.resident) startForegroundService(android.content.Intent(this, TurnService::class.java))
    }

    /** しばらく戻ってこなければ、モデルを下ろす。背後ではプロセスが止められるので、OS に起こしてもらう。 */
    private fun hidden() {
        visible.value = false
        releaseLater()
    }

    /** 背後にいる間に、利用者が決めた時間がたったら、モデルを下ろす。 */
    fun releaseLater() {
        if (visible.value) return
        val wait = settings.keepMinutes * 60_000L
        if (wait > 0) getSystemService(JobScheduler::class.java).schedule(
            JobInfo.Builder(ReleaseService.ID, ComponentName(this, ReleaseService::class.java))
                .setMinimumLatency(wait).setOverrideDeadline(wait + 60_000).build())
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 背後に回っただけでも届くので、本当に足りないときだけ下ろす
        if (level < TRIM_MEMORY_BACKGROUND || visible.value) return
        val info = ActivityManager.MemoryInfo().also { getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        if (info.lowMemory) chat.releaseIfIdle("メモリ不足")
    }

    /** 照合の済んだファイルだけを使う。開発中の版に限り、計測で転送したファイルも使う。 */
    private fun findModel(name: String): File? =
        registry.entries.value.firstOrNull { it.spec.fileName == name && files.status(it) == FileStatus.Installed }?.let(files::file)
            ?: File("/data/local/tmp/llmbench", name).takeIf { debuggable && it.canRead() }

    /** 会話で選べるモデル。加えたものは、ファイルが揃ってから出す。 */
    fun choices() = registry.entries.value.filter { !it.own || files.status(it) == FileStatus.Installed }.map { it.spec }

    /** 計測で転送したファイルだけで動く状態か。 */
    fun borrowed(entry: ModelEntry) = files.status(entry) != FileStatus.Installed && findModel(entry.spec.fileName) != null

    private val debuggable get() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
}

/** 選んだ検索サービスを、使えないときの代わりも含めて並べる。自分で選んだときは、ほかの会社には送らない。 */
object SearchPlan {
    fun of(chosen: Provider?): List<Provider> =
        if (chosen == null) listOf(Provider.Exa, Provider.Parallel, Provider.Wikipedia) else listOf(chosen, Provider.Wikipedia).distinct()
}

/** 背後に回って決めた時間がたったときに、モデルを下ろす。 */
class ReleaseService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as HarnessApp
        if (app.visible.value) return false
        app.scope.launch {
            // 返答の途中なら、間をおいてもう一度起こしてもらう
            val release = app.chat.releaseIfIdle("背後で時間がたった")
            release?.join()
            jobFinished(params, release == null)
        }
        return true
    }
    override fun onStopJob(params: JobParameters) = false
    companion object { const val ID = 1 }
}

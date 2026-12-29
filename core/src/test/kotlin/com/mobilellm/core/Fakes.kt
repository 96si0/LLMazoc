package com.mobilellm.core

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.testTimeSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

fun call(name: String, json: String = "{}") = RawToolCall(name, Json.parseToJsonElement(json) as JsonObject)

val ADD = call("add_event", """{"title":"歯医者","date":"2027-01-15","start":"10:00","end":"11:00"}""")
val SEARCH = call("search_notes", """{"query":"合宿"}""")

/** 決めた応答を1回分ずつ返す。 */
class Reply(
    val text: String = "",
    val calls: List<RawToolCall> = emptyList(),
    val stop: StopReason = StopReason.Complete,
    val takes: Duration = Duration.ZERO,
    val hang: Boolean = false,
    val error: Throwable? = null,
    val finish: Boolean = true,
    val thought: String = "",
    val outputTokens: Int = 0,
)

fun say(text: String) = Reply(text)
fun use(vararg calls: RawToolCall) = Reply(calls = calls.toList())

class FakeContext(private val replies: List<Reply>) : ContextManager, WorkingContext {
    val inputs = mutableListOf<ModelInput>()
    val tokens = mutableListOf<Int>()
    var compactions = 0
    var fits = true
    var committed = 0
    var discarded = 0
    var beginError: Exception? = null
    var commitError: Exception? = null

    override suspend fun begin(conversationId: Long, turnId: Long): WorkingContext {
        beginError?.let { throw it }
        return this
    }
    override fun fits(input: ModelInput, outputTokens: Int) = fits
    override suspend fun compact(input: ModelInput, outputTokens: Int) { compactions++; fits = true }
    override fun send(input: ModelInput, outputTokens: Int): Flow<ModelEvent> = flow {
        val r = replies.getOrNull(inputs.size) ?: error("応答の用意が足りない")
        inputs += input
        tokens += outputTokens
        delay(r.takes)
        if (r.thought.isNotEmpty()) emit(ModelEvent.ThoughtDelta(r.thought))
        if (r.text.isNotEmpty()) emit(ModelEvent.TextDelta(r.text))
        if (r.hang) awaitCancellation()
        r.error?.let { throw it }
        if (r.finish) emit(ModelEvent.Finished(r.calls, r.stop, GenStats(outputTokens = r.outputTokens)))
    }
    override suspend fun commit() { commitError?.let { throw it }; committed++ }
    override suspend fun discard() { discarded++ }

    fun results(i: Int) = (inputs[i] as ModelInput.ToolResults).replies
}

class FakeStore : ConversationStore {
    class Row(val name: String, var state: ToolState, var reply: String? = null, val history: MutableList<ToolState>)
    val tools = mutableListOf<Row>()
    val callTexts = mutableListOf<String>()
    var end: TurnEnd? = null
    var ends = 0
    var failRunning = false
    var failEnd = false
    override suspend fun beginTurn(conversationId: Long, userText: String, files: List<FileRef>) = 1L
    var thought: String? = null
    override suspend fun saveThought(turnId: Long, text: String) { thought = text }
    override suspend fun addCalls(turnId: Long, text: String, calls: List<RawToolCall>): Long { callTexts += text; return 1 }
    override suspend fun addTool(turnId: Long, messageId: Long, name: String, args: String, state: ToolState): Long {
        if (failRunning && state == ToolState.Running) error("書き込めない")
        tools += Row(name, state, history = mutableListOf(state)); return tools.size - 1L
    }
    override suspend fun updateTool(toolId: Long, state: ToolState, reply: String?, source: String?) {
        if (failRunning && state == ToolState.Running) error("書き込めない")
        tools[toolId.toInt()].let { it.state = state; it.reply = reply; it.history += state }
    }
    override suspend fun endTurn(turnId: Long, end: TurnEnd) { ends++; if (failEnd) error("書き込めない"); this.end = end }
    val states get() = tools.map { it.state }
}

class FakeTool(
    override val spec: ToolSpec,
    private val risk: Risk = Risk.Auto,
    private val run: suspend (ToolArgs) -> ToolResult = { ToolResult.Ok(JsonPrimitive("済")) },
) : Tool {
    val ran = mutableListOf<ToolArgs>()
    override fun risk(args: ToolArgs) = risk
    override fun preview(args: ToolArgs) = "${spec.name} $args"
    override suspend fun execute(args: ToolArgs): ToolResult { ran += args; return run(args) }
}

class Rig(
    vararg replies: Reply,
    val search: FakeTool = FakeTool(InitialTools.searchNotes),
    val add: FakeTool = FakeTool(InitialTools.addEvent, Risk.Confirm),
    val limits: Limits = Limits.Gemma12B,
) {
    val context = FakeContext(replies.toList())
    val store = FakeStore()
    val load = MutableStateFlow(LoadLevel.Normal)
    val asked = mutableListOf<ApprovalRequest>()
    var blocked: String? = null
    var obtain: suspend () -> Unit = {}
    private val policy = object : ToolPolicy {
        override fun blockedReason(toolName: String) = blocked
        override suspend fun obtain(toolName: String) = this@Rig.obtain()
    }
    var approve: suspend (ApprovalRequest) -> Boolean = { true }

    fun loop(scope: TestScope) = AgentLoop(
        context, ToolGate(ToolRegistry(listOf(search, add)), policy), store,
        { asked += it; approve(it) }, load, limits, scope.testTimeSource,
    )

    suspend fun run(scope: TestScope, hot: Boolean = false): List<TurnEvent> =
        loop(scope).run(1, "依頼", hot).toList().also { checkTransitions(it) }
}

val List<TurnEvent>.end get() = (last() as TurnEvent.Ended).end

private val NEXT: Map<String, Set<String>> = mapOf(
    "Preparing" to setOf("Generating", "Paused", "End"),
    "Generating" to setOf("Preparing", "Checking", "Reviewing", "End"),
    "Reviewing" to setOf("Reviewing", "End"),
    "AwaitingPermission" to setOf("Checking", "End"),
    "Checking" to setOf("AwaitingPermission", "AwaitingApproval", "RunningTool", "Generating", "Preparing", "Paused", "End"),
    "AwaitingApproval" to setOf("RunningTool", "Checking", "Generating", "Preparing", "Paused", "End"),
    "RunningTool" to setOf("Checking", "Generating", "Preparing", "Paused", "End"),
    "Paused" to setOf("Generating", "Preparing", "End"),
)

/** 設計書7章の表にない移り方をしていないか。終わりの通知は必ず最後に1度だけ。 */
fun checkTransitions(events: List<TurnEvent>) {
    val names = events.mapNotNull {
        when (it) {
            is TurnEvent.State -> it.state::class.simpleName!!
            is TurnEvent.Ended -> "End"
            else -> null
        }
    }
    check(names.first() == "Preparing" && names.count { it == "End" } == 1 && events.last() is TurnEvent.Ended) { names }
    names.zipWithNext { a, b -> check(b in NEXT.getValue(a)) { "$a → $b: $names" } }
}

val shortly = 100.milliseconds

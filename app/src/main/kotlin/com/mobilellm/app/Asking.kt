package com.mobilellm.app

import com.mobilellm.core.ApprovalRequest
import com.mobilellm.core.Approver
import com.mobilellm.core.InitialTools
import com.mobilellm.core.MemoryTool
import com.mobilellm.core.ResearchTools
import com.mobilellm.core.ToolPolicy
import com.mobilellm.tools.CalendarTools
import com.mobilellm.tools.TimerTool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** 承認待ちの1件。答えは1度だけ受け付ける。 */
class PendingApproval(val request: ApprovalRequest) {
    internal val answer = CompletableDeferred<Boolean>()
    fun respond(ok: Boolean) { answer.complete(ok) }
}

/** ループの承認の求めを画面につなぐ。画面が答えないかぎり true にはならない。 */
class ApprovalDesk : Approver {
    val pending = MutableStateFlow<PendingApproval?>(null)

    override suspend fun ask(request: ApprovalRequest): Boolean {
        val p = PendingApproval(request)
        pending.value = p
        try { return p.answer.await() } finally { pending.compareAndSet(p, null) }
    }
}

/** 設定、端末の権限、画面の状態から、ツールを使えるかを決める。 */
class AppPolicy(
    private val settings: Settings,
    private val calendar: CalendarTools,
    private val timer: TimerTool,
    private val visible: StateFlow<Boolean>,
    private val web: () -> Boolean,
    private val memory: () -> Boolean,
) : ToolPolicy {
    /** 画面に、端末の権限を求めさせる。答えが出たら complete される。 */
    val permission = MutableStateFlow<CompletableDeferred<Unit>?>(null)

    override fun blockedReason(toolName: String): String? = when {
        !settings.enabled(toolName) -> "このツールは、利用者が設定で無効にしています。"
        toolName in WEB && !web() -> "Web は、利用者が切っています。"
        toolName == MemoryTool.SPEC.name && !memory() -> "記憶は、利用者が切っています。"
        toolName in CalendarTools.NAMES -> calendar.blockedReason(toolName)
        toolName == InitialTools.setTimer.name -> timer.blockedReason()
        else -> null
    }

    override suspend fun obtain(toolName: String) {
        if (!settings.enabled(toolName) || toolName in WEB || toolName == MemoryTool.SPEC.name) return
        if (toolName in CalendarTools.NAMES) {
            val asked = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) { permission.value = asked }
            try { asked.await() } finally { permission.compareAndSet(asked, null) }
        } else visible.first { it }
    }

    private companion object { val WEB = setOf(ResearchTools.webSearch.name, ResearchTools.readPage.name) }
}

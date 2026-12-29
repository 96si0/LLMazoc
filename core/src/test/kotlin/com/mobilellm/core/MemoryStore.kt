package com.mobilellm.core

/** テスト用の、メモリ上の正本。 */
class MemoryStore : ConversationStore, HistorySource {
    private class Row(val name: String, var state: ToolState, var reply: String?)
    private class Step(val text: String, val calls: List<RawToolCall>) { val rows = mutableListOf<Row>() }
    private class Turn(val id: Long, val conversationId: Long, val user: String, val files: List<FileRef>) {
        val steps = mutableListOf<Step>()
        var end: TurnEnd? = null
    }

    private val turns = mutableListOf<Turn>()
    private val steps = mutableListOf<Step>()
    private val rows = mutableListOf<Row>()

    override suspend fun beginTurn(conversationId: Long, userText: String, files: List<FileRef>): Long = synchronized(this) {
        Turn(turns.size + 1L, conversationId, userText, files).also(turns::add).id
    }

    override suspend fun addCalls(turnId: Long, text: String, calls: List<RawToolCall>): Long = synchronized(this) {
        val step = Step(text, calls)
        turn(turnId).steps += step
        steps += step
        steps.lastIndex.toLong()
    }

    override suspend fun addTool(turnId: Long, messageId: Long, name: String, args: String, state: ToolState): Long = synchronized(this) {
        val row = Row(name, state, null)
        steps[messageId.toInt()].rows += row
        rows += row
        rows.lastIndex.toLong()
    }

    override suspend fun updateTool(toolId: Long, state: ToolState, reply: String?, source: String?): Unit = synchronized(this) {
        rows[toolId.toInt()].let { it.state = state; it.reply = reply }
    }

    override suspend fun saveThought(turnId: Long, text: String) {}

    override suspend fun endTurn(turnId: Long, end: TurnEnd): Unit = synchronized(this) { turn(turnId).end = end }

    override suspend fun turns(conversationId: Long): List<TurnRecord> = synchronized(this) {
        turns.filter { it.conversationId == conversationId }.map { t ->
            TurnRecord(t.id, t.user, t.steps.map { s ->
                StepRecord(s.text, s.calls, s.calls.indices.map { i -> s.rows.getOrNull(i)?.reply(s.calls[i].name) },
                    ran = s.rows.any { it.state in RAN })
            }, t.end, t.files)
        }
    }

    val summaries = HashMap<Long, Summary>()
    override suspend fun summary(conversationId: Long) = summaries[conversationId]
    override suspend fun saveSummary(conversationId: Long, summary: Summary) { summaries[conversationId] = summary }

    private fun Row.reply(name: String): ToolReply? {
        val json = reply ?: when (state) {
            ToolState.Unknown -> ToolResult.Fail("中断したため結果が不明です。実行済みかもしれません。").toModelJson(200)
            else -> return null
        }
        return ToolReply(name, json)
    }

    private fun turn(id: Long) = turns[(id - 1).toInt()]

    private companion object { val RAN = setOf(ToolState.Running, ToolState.Done, ToolState.Unknown) }
}

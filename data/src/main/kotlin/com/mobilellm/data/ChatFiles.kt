package com.mobilellm.data

import kotlinx.serialization.json.*

/** 会話の書き出しと取り込み。Open WebUI の会話の JSON と同じ形なので、互いに移せる。 */
class ChatFiles(private val store: ChatStore, private val now: () -> Long = System::currentTimeMillis) {

    /** 残さない会話は書き出さない。 */
    suspend fun export(only: Long? = null): String {
        val all = store.conversations().filter { only == null || it.id == only }
        return JSON.encodeToString(JsonArray.serializer(), JsonArray(all.map { chat(it) }))
    }

    private suspend fun chat(c: ConversationInfo): JsonObject {
        val (turns, parents, head) = store.everything(c.id)
        // 同じ発言への作り直しは、1つの発言に付いた複数の返答として書く
        val owner = HashMap<Long, Long>()
        for (t in turns) owner[t.id] = turns.first { parents[it.id] == parents[t.id] && it.user == t.user && it.files == t.files }.id
        val children = HashMap<String, MutableList<String>>()
        val nodes = LinkedHashMap<String, JsonObjectBuilder.() -> Unit>()
        val at = c.updatedAt / 1000
        for (t in turns) {
            val u = "u${owner.getValue(t.id)}"; val a = "a${t.id}"
            val above = parents[t.id]?.let { "a$it" }
            if (u !in nodes) {
                above?.let { children.getOrPut(it) { ArrayList() } += u }
                nodes[u] = {
                    put("id", u); put("parentId", above); put("role", "user"); put("timestamp", at)
                    put("content", t.user + t.files.joinToString("") { "\n（添付: ${it.name}）" })
                }
            }
            children.getOrPut(u) { ArrayList() } += a
            nodes[a] = {
                put("id", a); put("parentId", u); put("role", "assistant"); put("timestamp", at); put("done", true)
                val body = (t.steps.map { it.first } + t.end?.text.orEmpty()).filter { it.isNotBlank() }.joinToString("\n\n")
                val pages = t.steps.flatMap { it.second }.mapNotNull { it.source }.flatMap { it.lines() }.filter { it.startsWith("https://") }.distinct()
                put("content", body + if (pages.isEmpty()) "" else "\n\n読んだページ:\n" + pages.joinToString("\n"))
                put("model", t.model ?: "local")
            }
        }
        return buildJsonObject {
            put("id", "mobile-${c.id}"); put("title", c.title); put("pinned", c.pinned); put("archived", false)
            put("created_at", at); put("updated_at", at); putJsonObject("meta") { putJsonArray("tags") {} }
            putJsonObject("chat") {
                put("title", c.title); putJsonArray("models") { turns.mapNotNull { it.model }.distinct().forEach { add(it) } }
                putJsonObject("history") {
                    put("currentId", head?.let { "a$it" })
                    putJsonObject("messages") { for ((id, body) in nodes) putJsonObject(id) { body(); putJsonArray("childrenIds") { children[id].orEmpty().forEach { add(it) } } } }
                }
            }
        }
    }

    /** 取り込めた数と、読めずに飛ばした数。 */
    data class Result(val added: Int, val skipped: Int)

    /** 形がまったく違えば [IllegalArgumentException]。 */
    suspend fun import(text: String): Result {
        val root = try { Json.parseToJsonElement(text) } catch (e: Exception) { throw IllegalArgumentException("JSON のファイルではありません。", e) }
        val list = when (root) { is JsonArray -> root; is JsonObject -> listOf(root); else -> throw IllegalArgumentException("会話のファイルではありません。") }
        var added = 0
        for (e in list) if (runCatching { one(e.jsonObject) }.getOrElse { if (it is kotlin.coroutines.cancellation.CancellationException) throw it else false }) added++
        require(added > 0) { "会話が見つかりませんでした。" }
        return Result(added, list.size - added)
    }

    private class Node(val id: String, val parent: String?, val role: String, val text: String, val model: String?, val at: Long)

    private suspend fun one(e: JsonObject): Boolean {
        val chat = e["chat"] as? JsonObject ?: e
        val history = chat["history"] as? JsonObject
        val raw = history?.get("messages") as? JsonObject
        val fallback = millis(e["updated_at"]) ?: now()
        val nodes = LinkedHashMap<String, Node>()
        if (raw != null) for ((id, m) in raw) node(id, m.jsonObject, m.jsonObject.string("parentId"), fallback).let { nodes[id] = it }
        else {
            var last: String? = null
            (chat["messages"] as? JsonArray).orEmpty().forEachIndexed { i, m -> nodes["m$i"] = node("m$i", m.jsonObject, last, fallback); last = "m$i" }
        }
        // 親を先に並べる。壊れたファイルで輪になっていても終わるよう、たどった所は1度だけ通る
        val below = nodes.values.groupBy { it.parent?.takeIf(nodes::containsKey) }
        val order = ArrayList<ChatStore.Imported>()
        val index = HashMap<String, Int>() // 返答や発言の番号 → その所で終わる依頼の位置
        val stack = ArrayDeque<Triple<Node, Int?, String?>>() // 節、上の依頼、まだ返答のない発言
        fun push(parent: String?, turn: Int?, asked: String?) = below[parent].orEmpty().asReversed().forEach { stack.addLast(Triple(it, turn, asked)) }
        push(null, null, null)
        while (stack.isNotEmpty()) {
            val (n, turn, asked) = stack.removeLast()
            if (n.id in index) continue
            var here = turn
            var question = asked
            when (n.role) {
                "user" -> {
                    question = listOfNotNull(asked, n.text).joinToString("\n\n")
                    if (below[n.id].isNullOrEmpty()) { order += ChatStore.Imported(turn, question, null, null, null, n.at); here = order.lastIndex; question = null }
                }
                "assistant" -> {
                    val (body, thought) = split(n.text)
                    order += ChatStore.Imported(turn, asked ?: "（続き）", body, thought, n.model, n.at); here = order.lastIndex; question = null
                }
            }
            index[n.id] = here ?: -1
            push(n.id, here, question)
        }
        if (order.isEmpty()) return false
        val head = history?.string("currentId")?.let(index::get)?.takeIf { it >= 0 } ?: order.lastIndex
        val title = e.string("title") ?: chat.string("title") ?: order.first().user.take(30)
        store.import(title, order, head, (e["pinned"] as? JsonPrimitive)?.booleanOrNull == true, millis(e["created_at"]) ?: fallback, fallback)
        return true
    }

    private fun node(id: String, m: JsonObject, parent: String?, at: Long): Node {
        val content = when (val c = m["content"]) {
            is JsonPrimitive -> c.contentOrNull.orEmpty()
            is JsonArray -> c.mapNotNull { (it as? JsonObject)?.string("text") }.joinToString("\n")
            else -> ""
        }
        return Node(id, parent, m.string("role").orEmpty(), content, m.string("model"), millis(m["timestamp"]) ?: at)
    }

    /** 返答の中に畳んで書かれた「考えた内容」を分ける。 */
    private fun split(text: String): Pair<String, String?> {
        val thoughts = REASONING.findAll(text).map { it.groupValues[1].replace(Regex("(?s)<summary>.*?</summary>"), "").replace("&gt;", ">").replace("&lt;", "<").replace("&amp;", "&").trim() }.toList()
        return REASONING.replace(text, "").trim() to thoughts.joinToString("\n\n").ifBlank { null }
    }

    private fun JsonObject.string(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull

    /** 秒で書かれたものとミリ秒で書かれたものがある。 */
    private fun millis(e: JsonElement?): Long? = (e as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0 }?.let { if (it < 100_000_000_000) (it * 1000).toLong() else it.toLong() }

    private companion object {
        val JSON = Json { prettyPrint = false }
        val REASONING = Regex("(?s)<details type=\"reasoning\"[^>]*>(.*?)</details>")
    }
}

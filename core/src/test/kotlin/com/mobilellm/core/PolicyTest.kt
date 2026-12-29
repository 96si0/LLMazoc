package com.mobilellm.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class LoadPolicyTest {
    private fun walk(vararg headroom: Float) = headroom.runningFold(LoadLevel.Normal) { l, h -> LoadPolicy.next(l, DeviceState(h)) }.drop(1)

    @Test fun 境目で行き来しない() {
        assertEquals(listOf(LoadLevel.Reduced, LoadLevel.Reduced, LoadLevel.Normal, LoadLevel.Normal), walk(0.86f, 0.82f, 0.79f, 0.84f))
        assertEquals(listOf(LoadLevel.Pause, LoadLevel.Pause, LoadLevel.Reduced), walk(0.96f, 0.92f, 0.89f))
    }

    @Test fun 電池と省電力と強い過熱() {
        val n = LoadLevel.Normal
        assertEquals(LoadLevel.Pause, LoadPolicy.next(n, DeviceState(0.5f, batteryPercent = 14)))
        assertEquals(n, LoadPolicy.next(n, DeviceState(0.5f, batteryPercent = 14, charging = true)))
        assertEquals(LoadLevel.Reduced, LoadPolicy.next(n, DeviceState(0.5f, powerSave = true)))
        assertEquals(LoadLevel.Stop, LoadPolicy.next(n, DeviceState(null, severe = true)))
        assertEquals(n, LoadPolicy.next(LoadLevel.Stop, DeviceState(null)))
    }
}

class NoteToolsTest {
    private class Fake(val notes: List<Note>) : NoteStore {
        val asked = mutableListOf<List<String>>()
        override suspend fun search(words: List<String>, limit: Int): NoteHits {
            asked += words
            val hit = notes.filter { n -> words.any { it in n.title + n.text } }
            return NoteHits(hit.take(limit), hit.size)
        }
        override suspend fun save(title: String, text: String) = 1L
        override suspend fun all() = notes
        override suspend fun delete(id: Long) {}
    }
    private suspend fun ask(store: NoteStore, q: String): String {
        val gate = ToolGate(ToolRegistry(NoteTools(store).run { listOf(search, save) }))
        val run = gate.check(call("search_notes", """{"query":"$q"}""")) as Verdict.Run
        return run.tool.execute(run.args).toModelJson(400)
    }

    @Test fun 続け書きは助詞で区切って探し直す() = runTest {
        val s = Fake(listOf(Note(1, "合宿", "集合時刻は 7:45", 0)))
        assertTrue("7:45" in ask(s, "合宿の集合時刻"))
        assertEquals(listOf(listOf("合宿の集合時刻"), listOf("合宿", "集合時刻")), s.asked)
    }

    @Test fun 長い本文は一致した所の周りを返す() = runTest {
        val s = Fake(listOf(Note(1, "旅行", "あ".repeat(500) + "暗証は鍵の色" + "い".repeat(500), 0)))
        val r = ask(s, "暗証")
        assertTrue("暗証は鍵の色" in r && r.length < 200)
    }

    @Test fun 多すぎれば件数で伝える() = runTest {
        val r = ask(Fake((1L..12L).map { Note(it, "合宿$it", "あ".repeat(200), 0) }), "合宿")
        assertTrue(r.length <= 400 && Regex("ほか\\d+件").containsMatchIn(r), r)
        assertTrue("該当" in ask(Fake(emptyList()), "合宿"))
    }
}

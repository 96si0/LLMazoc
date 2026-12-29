package com.mobilellm.models

import com.mobilellm.core.Models
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** 偽のサーバーで、配布元のふるまいと通信の乱れを再現する。 */
class ModelStoreTest {
    private val body = Random(1).nextBytes(3_000_000)
    private val entry = ModelEntry(Models.GemmaE2B, "r", "v", body.size.toLong(), sha(body), "test")
    private val dir: File = kotlin.io.path.createTempDirectory("models").toFile()
    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val ranges = mutableListOf<String?>()
    private val agents = mutableSetOf<String?>()
    private var free = 10_000_000_000L
    private var handler: (HttpExchange) -> Unit = ::serve
    private val store = ModelStore(dir, { free }, { it.host == "127.0.0.1" || it.host == "huggingface.co" })
    private val part get() = File(dir, entry.spec.fileName + ".part")

    @BeforeTest fun start() {
        server.executor = threads
        server.createContext("/") { x ->
            ranges += x.requestHeaders.getFirst("Range"); agents += x.requestHeaders.getFirst("User-agent")
            try { handler(x) } finally { x.close() }
        }
        server.start()
    }

    @AfterTest fun stop() { server.stop(0); threads.shutdownNow(); dir.deleteRecursively() }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun local(url: URL): HttpURLConnection =
        URI("http://127.0.0.1:${server.address.port}${url.path}").toURL().openConnection() as HttpURLConnection
    private suspend fun get(progress: (Progress) -> Unit = {}) = store.download(entry, ::local, progress)

    /** [cut] バイト送ったところで切る。 */
    private fun serve(x: HttpExchange, cut: Int = Int.MAX_VALUE, data: ByteArray = body, honourRange: Boolean = true) {
        val from = x.requestHeaders.getFirst("Range")?.takeIf { honourRange }?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
        if (from > 0) x.responseHeaders.add("Content-Range", "bytes $from-${data.size - 1}/${data.size}")
        x.sendResponseHeaders(if (from > 0) 206 else 200, (data.size - from).toLong())
        x.responseBody.write(data, from, minOf(cut, data.size - from))
        x.responseBody.flush()
    }
    private fun serve(x: HttpExchange) = serve(x, Int.MAX_VALUE)

    @Test fun 全体を取って照合する() = runBlocking {
        val phases = mutableSetOf<Progress.Phase>()
        val f = get { phases += it.phase }
        assertContentEquals(body, f.readBytes())
        assertEquals(FileStatus.Installed, store.status(entry))
        assertEquals(setOf(Progress.Phase.Downloading, Progress.Phase.Verifying), phases)
        assertFalse(part.exists())
        get()
        assertEquals(1, ranges.size, "取り終えていれば通信しない")
        assertEquals(setOf<String?>("model-downloader"), agents)
    }

    @Test fun 途中で切れたら続きから取る() = runBlocking {
        handler = { serve(it, cut = 1_000_000) }
        assertTrue(assertFailsWith<DownloadException.Interrupted> { get() }.retry)
        val kept = part.length()
        assertTrue(kept in 1..1_000_000)
        assertEquals(FileStatus.Partial(kept), store.status(entry))
        handler = ::serve
        val seen = mutableListOf<Long>()
        assertContentEquals(body, get { seen += it.done }.readBytes())
        assertEquals("bytes=$kept-", ranges.last())
        assertEquals(kept, seen.first())
    }

    @Test fun 範囲の指定が通らなければ最初から取り直す() = runBlocking {
        part.writeBytes(ByteArray(500_000) { 7 })
        handler = { serve(it, honourRange = false) }
        assertContentEquals(body, get().readBytes())
    }

    @Test fun ずれた範囲が返っても書き足さない() = runBlocking {
        part.writeBytes(body.copyOf(500_000))
        handler = { x ->
            x.responseHeaders.add("Content-Range", "bytes 0-${body.size - 1}/${body.size}")
            x.sendResponseHeaders(206, body.size.toLong()); x.responseBody.write(body)
        }
        assertContentEquals(body, get().readBytes())
    }

    @Test fun 照合に失敗したら消す() = runBlocking {
        handler = { serve(it, data = body.copyOf().also { b -> b[100]++ }) }
        assertFalse(assertFailsWith<DownloadException.Corrupt> { get() }.retry)
        assertEquals(FileStatus.Missing, store.status(entry))
    }

    @Test fun 予定より大きければ捨てる() = runBlocking {
        handler = { serve(it, data = body + ByteArray(10)) }
        assertFailsWith<DownloadException.Corrupt> { get() }
        assertEquals(FileStatus.Missing, store.status(entry))
    }

    @Test fun 空きが足りなければ始めない() = runBlocking {
        free = 2_000_000_000
        assertFailsWith<DownloadException.NoSpace> { get() }
        assertTrue(ranges.isEmpty())
    }

    @Test fun 取り切った後に落ちていたら通信せずに照合する() = runBlocking {
        part.writeBytes(body)
        free = 0
        assertContentEquals(body, get().readBytes())
        assertTrue(ranges.isEmpty())
    }

    @Test fun 転送をたどるときも範囲を付ける() = runBlocking {
        part.writeBytes(body.copyOf(1000))
        handler = { x ->
            if (x.requestURI.path == "/cdn") serve(x)
            else { x.responseHeaders.add("Location", "/cdn"); x.sendResponseHeaders(302, -1) }
        }
        assertContentEquals(body, get().readBytes())
        assertEquals(listOf<String?>("bytes=1000-", "bytes=1000-"), ranges)
    }

    @Test fun 許可していない先には転送されない() = runBlocking {
        handler = { x -> x.responseHeaders.add("Location", "https://example.com/x"); x.sendResponseHeaders(302, -1) }
        assertFailsWith<DownloadException.Refused> { get() }
        assertEquals(1, ranges.size)
    }

    @Test fun 既定では暗号化された配布元だけに接続する() = runBlocking {
        handler = { x -> x.responseHeaders.add("Location", "http://huggingface.co/x"); x.sendResponseHeaders(302, -1) }
        assertFailsWith<DownloadException.Refused> { ModelStore(dir, { free }).download(entry, ::local) }
        assertEquals(1, ranges.size)
    }

    @Test fun 一時的な応答だけをやり直しの対象にする() = runBlocking {
        for ((code, retry) in listOf(503 to true, 429 to true, 404 to false, 403 to false)) {
            handler = { it.sendResponseHeaders(code, -1) }
            assertEquals(retry, assertFailsWith<DownloadException> { get() }.retry, "$code")
        }
    }

    @Test fun 応答を待っている間も取り消せて書いた分は残る() = runBlocking {
        val reached = CompletableDeferred<Unit>()
        val rest = CountDownLatch(1)
        handler = { x ->
            serve(x, cut = 1_000_000); rest.await()
            runCatching { x.responseBody.write(ByteArray(500_000)); x.responseBody.flush() }
        }
        val job = launch { get { if (it.done >= 900_000) reached.complete(Unit) } }
        reached.await()
        withTimeout(3_000) { job.cancelAndJoin() }
        val kept = part.length()
        assertTrue(kept >= 900_000)
        // 取り消した後に届いた分は書かない
        rest.countDown(); Thread.sleep(300)
        assertEquals(kept, part.length())
        handler = ::serve
        assertContentEquals(body, get().readBytes())
    }

    @Test fun 一覧の接続先と照合値の形が正しい() {
        for (e in ModelCatalog.entries) {
            assertTrue(e.sha256.matches(Regex("[0-9a-f]{64}")) && e.revision.matches(Regex("[0-9a-f]{40}")))
            assertTrue(e.url.startsWith("https://huggingface.co/litert-community/"))
        }
        assertEquals(ModelCatalog.entries.size, ModelCatalog.entries.map { it.spec.id }.toSet().size)
    }
}

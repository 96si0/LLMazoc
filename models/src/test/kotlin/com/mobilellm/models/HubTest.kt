package com.mobilellm.models

import com.sun.net.httpserver.HttpServer
import com.mobilellm.core.EngineKind
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class HubTest {
    private val body = Fake.chat(tail = 1_000_000)
    private val seen = mutableListOf<Triple<String, String?, String?>>()
    private var token: String? = null
    private var code = 200
    private val sha = "0".repeat(64); private val commit = "1".repeat(40)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { x ->
            seen += Triple(x.requestURI.toString(), x.requestHeaders.getFirst("Range"), x.requestHeaders.getFirst("Authorization"))
            val p = x.requestURI.path
            val out = when {
                code != 200 -> ByteArray(0)
                p == "/api/models" -> """[{"id":"a/b","downloads":12,"gated":false,"tags":["license:mit"]},{"id":"c/d","gated":"auto"},{"no":1}]""".toByteArray()
                p.startsWith("/api/models/") -> """{"id":"a/b","sha":"$commit","gated":"manual","cardData":{"license":"gemma"},"gguf":{"architecture":"qwen3","context_length":40960,"chat_template":"{{ tools }}"},"siblings":[
                    {"rfilename":"README.md","size":3},{"rfilename":"x/m 1.litertlm","size":${body.size},"lfs":{"sha256":"$sha"}},{"rfilename":"n.litertlm","size":5},{"rfilename":"mmproj-q.gguf","size":9,"lfs":{"sha256":"$sha"}},{"rfilename":"w.safetensors","size":9},{"rfilename":"q.gguf","size":9,"lfs":{"sha256":"$sha"}}]}""".toByteArray()
                else -> body
            }
            if (p.startsWith("/a/b/resolve/")) { x.responseHeaders.add("Location", "https://cdn.hf.co/blob?x=1"); x.sendResponseHeaders(302, -1) }
            else { x.sendResponseHeaders(code, if (code == 200) out.size.toLong() else -1); if (code == 200) runCatching { x.responseBody.write(out) } }
            x.close()
        }
        start()
    }
    @AfterTest fun stop() = server.stop(0)
    private fun local(url: URL) = URI("http://127.0.0.1:${server.address.port}${url.file}").toURL().openConnection() as HttpURLConnection
    private val hub = Hub({ token }, connect = ::local)

    @Test fun 名前とURLを見分ける() {
        for (s in listOf("a/b", " https://huggingface.co/a/b ", "huggingface.co/a/b/tree/main", "https://huggingface.co/a/b/blob/main/x.litertlm?download=true", "https://hf.co/a/b#x")) assertEquals("a/b", Hub.repo(s), s)
        for (s in listOf("gemma 4", "gemma", "https://huggingface.co/a", "https://example.com/a/b", "https://huggingface.co/datasets/a", "a/b/c", "../x", "あ/い")) assertNull(Hub.repo(s), s)
    }

    @Test fun 探して中身を調べる() = runBlocking {
        assertEquals(listOf(HubRepo("a/b", 12, "mit", false), HubRepo("c/d", 0, "", true)), hub.search("gemma 4&x"))
        assertTrue("search=gemma+4%26x&" in seen.last().first)
        val l = hub.list("a/b")
        assertTrue(l.gated); assertEquals(listOf(".safetensors"), l.others)
        assertEquals(listOf(HubFile("a/b", commit, "x/m 1.litertlm", body.size.toLong(), sha, "gemma"), HubFile("a/b", commit, "q.gguf", 9, sha, "gemma", GgufMeta("qwen3", 40960, "{{ tools }}"))), l.files, "照合できる値のないファイルは載せない")
        val before = seen.size; val q = hub.inspect(l.files[1])
        assertEquals(before, seen.size, "GGUF は一覧の説明で判断する"); assertEquals(EngineKind.LlamaCpp, q.spec.engine); assertTrue(q.spec.tools && !q.spec.thinking)
        val e = hub.inspect(l.files[0])
        assertEquals("bytes=0-524287", seen.last().second)
        assertTrue(seen[seen.size - 2].first.endsWith("/a/b/resolve/$commit/x/m%201.litertlm"))
        assertEquals(e.url, "https://huggingface.co/a/b/resolve/$commit/x/m%201.litertlm"); assertEquals("gemma", e.license)
    }

    @Test fun トークンは配布元にだけ送る() = runBlocking {
        token = "hf_x"; hub.inspect(HubFile("a/b", commit, "m.litertlm", 1, sha, ""))
        assertEquals(listOf<String?>("Bearer hf_x", null), seen.map { it.third })
    }

    @Test fun 断られたら理由を分ける() = runBlocking<Unit> {
        code = 401; assertFailsWith<DownloadException.Locked> { hub.list("a/b") }
        code = 404; assertFailsWith<DownloadException.Refused> { hub.list("a/b") }
        code = 503; assertFailsWith<DownloadException.Interrupted> { hub.search("x") }
        assertFailsWith<DownloadException.Refused> { Hub(allowed = { it.host == "elsewhere" }, connect = ::local).search("x") }
    }
}

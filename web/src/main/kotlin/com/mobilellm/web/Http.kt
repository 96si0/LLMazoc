package com.mobilellm.web

import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URL
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

class Response(val code: Int, val body: ByteArray, val type: String, val url: URL)

/** 利用者やモデルに見せてよい理由だけを入れる。 */
class WebException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Web への通信。暗号化した接続で、公開された相手とだけやり取りする。
 * 家庭内の機器や端末自身のアドレスは、ページの転送先に書かれていても開かない。
 */
class Http(private val allowed: (URL) -> Boolean = ::isPublic) {
    suspend fun get(url: String, maxBytes: Int = MAX_BYTES, headers: Map<String, String> = emptyMap()): Response = call(url, null, headers, maxBytes)
    suspend fun postJson(url: String, json: String, headers: Map<String, String>): Response =
        call(url, json.toByteArray(), headers + ("Content-Type" to "application/json"), MAX_BYTES)

    /** 応答を待つ間は取り消しに応じられないので、別のスレッドで行い、取り消したら接続を切ってすぐ戻る。 */
    private suspend fun call(first: String, body: ByteArray?, headers: Map<String, String>, maxBytes: Int): Response =
        suspendCancellableCoroutine { k ->
            var open: HttpURLConnection? = null
            thread(isDaemon = true, name = "web") {
                val result = runCatching { run(first, body, headers, maxBytes) { open = it; k.isActive } }
                if (k.isActive) result.fold(k::resume) { k.resumeWithException(it as? WebException ?: WebException("つながりませんでした", it)) }
            }
            k.invokeOnCancellation { open?.let { c -> thread(isDaemon = true) { c.disconnect() } } }
        }

    private fun run(first: String, body: ByteArray?, headers: Map<String, String>, maxBytes: Int, opened: (HttpURLConnection) -> Boolean): Response {
        var url = runCatching { URI(first).toURL() }.getOrElse { throw WebException("URL の形が正しくありません") }
        repeat(MAX_REDIRECTS) {
            if (!allowed(url)) throw WebException("開けない場所の URL です")
            val c = url.openConnection() as HttpURLConnection
            if (!opened(c)) throw WebException("取り消しました")
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = CONNECT_MS
                c.readTimeout = READ_MS
                // 標準の User-Agent には端末の機種名が入るので、置き換える
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (compatible; MobileLlmHarness/1.0)")
                c.setRequestProperty("Accept-Language", "ja,en;q=0.5")
                // 転送先が別のサイトなら、キーを渡さない
                if (url.host == URI(first).host) headers.forEach(c::setRequestProperty)
                if (body != null) {
                    c.requestMethod = "POST"; c.doOutput = true
                    c.outputStream.use { it.write(body) }
                }
                val code = c.responseCode
                if (code in REDIRECTS && body == null) {
                    val next = c.getHeaderField("Location") ?: throw WebException("転送先がありません")
                    url = url.toURI().resolve(next).toURL()
                    return@repeat
                }
                val stream = if (code < 400) c.inputStream else c.errorStream
                val bytes = stream?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(1 shl 15)
                    while (out.size() < maxBytes) {
                        val n = input.read(buffer, 0, minOf(buffer.size, maxBytes - out.size()))
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray()
                } ?: ByteArray(0)
                return Response(code, bytes, c.contentType.orEmpty(), url)
            } finally {
                c.disconnect()
            }
        }
        throw WebException("転送が多すぎます")
    }

    companion object {
        const val MAX_BYTES = 5_000_000
        private const val MAX_REDIRECTS = 6
        private const val CONNECT_MS = 4000
        private const val READ_MS = 7000
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        fun isPublic(url: URL): Boolean {
            if (url.protocol != "https" || url.userInfo != null || url.port !in setOf(-1, 443)) return false
            val all = try { InetAddress.getAllByName(url.host) } catch (e: IOException) { throw WebException("サイトが見つかりません", e) }
            return all.isNotEmpty() && all.all(::isPublic)
        }

        fun isPublic(a: InetAddress): Boolean {
            if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return false
            val b = a.address.map { it.toInt() and 0xff }
            return if (a is Inet6Address) b[0] and 0xfe != 0xfc // 組織内のアドレス
            else !(b[0] == 0 || b[0] >= 240 || (b[0] == 100 && b[1] in 64..127)) // 予約済みと、回線事業者の内側
        }
    }
}

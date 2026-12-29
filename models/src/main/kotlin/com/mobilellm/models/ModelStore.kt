package com.mobilellm.models

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

sealed interface FileStatus {
    data object Missing : FileStatus
    data class Partial(val bytes: Long) : FileStatus
    data object Installed : FileStatus
}

data class Progress(val phase: Phase, val done: Long, val total: Long) {
    enum class Phase { Downloading, Verifying, Copying }
}

/** [retry] が true なら、時間をおいて続きから取り直せば直る見込みがある。 */
sealed class DownloadException(message: String, val retry: Boolean, cause: Throwable? = null) : IOException(message, cause) {
    class NoSpace(val needed: Long, val free: Long) : DownloadException("空き容量が足りません", false)
    class Corrupt(detail: String) : DownloadException("ファイルが壊れています: $detail", false)
    class Refused(detail: String) : DownloadException("配布元から取得できません: $detail", false)
    class Locked : DownloadException("配布元の許可が必要です", false)
    class Interrupted(detail: String, cause: Throwable? = null) : DownloadException("通信が途切れました: $detail", true, cause)
}

/**
 * モデルのファイルを置く場所。ダウンロードで送るのは、ファイルの要求だけ。
 * 途中までのファイルは `.part` に置き、どこまで取ったかは常にその長さから判断する。
 */
class ModelStore(
    private val dir: File,
    private val freeBytes: () -> Long = { dir.usableSpace },
    allowed: (URL) -> Boolean = Fetch::isTrusted,
    token: () -> String? = { null },
) {
    private val fetch = Fetch(allowed, token)
    private val writing = Any()

    fun file(entry: ModelEntry) = File(dir, entry.spec.fileName)
    private fun part(entry: ModelEntry) = File(dir, entry.spec.fileName + ".part")

    /** 正式な名前のファイルは、照合が済んだものだけ。 */
    fun status(entry: ModelEntry): FileStatus = when {
        file(entry).length() == entry.bytes -> FileStatus.Installed
        part(entry).length() > 0 -> FileStatus.Partial(part(entry).length())
        else -> FileStatus.Missing
    }

    fun delete(entry: ModelEntry) {
        for (f in listOf(file(entry), part(entry))) if (f.exists() && !f.delete()) throw IOException("${f.name} を消せませんでした")
    }

    /**
     * 続きから取り、照合してから正式な名前に変える。取り消しても、書いた分は残る。
     * [connect] には、使う回線を指定した接続を渡す。
     */
    suspend fun download(
        entry: ModelEntry,
        connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
        onProgress: (Progress) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        val done = file(entry)
        if (status(entry) == FileStatus.Installed) return@withContext done
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("保存先を作れませんでした")
        val part = part(entry)
        if (part.length() > entry.bytes) part.delete()
        val needed = entry.bytes - part.length() + MARGIN
        freeBytes().let { if (part.length() < entry.bytes && it < needed) throw DownloadException.NoSpace(needed, it) }

        if (part.length() < entry.bytes) detached { closer -> fetch(entry, part, connect, closer, onProgress) }
        verify(entry, part, onProgress)
        done.delete()
        if (!part.renameTo(done)) throw IOException("${done.name} に名前を変えられませんでした")
        done
    }

    /**
     * 応答を待つ間は取り消しに応じられないので、別に走らせて、取り消したらすぐ戻る。
     * 取り残された通信は、[writing] の中で取り消しを確かめるため、もうファイルには書かない。
     */
    private suspend fun detached(block: suspend CoroutineScope.(AtomicReference<HttpURLConnection?>) -> Unit) {
        val open = AtomicReference<HttpURLConnection?>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val work = scope.async { block(open) }
        try {
            work.await()
        } finally {
            work.cancel()
            open.get()?.let { c -> thread(isDaemon = true) { c.disconnect() } }
        }
    }

    private suspend fun fetch(
        entry: ModelEntry, part: File, connect: (URL) -> HttpURLConnection,
        closer: AtomicReference<HttpURLConnection?>, onProgress: (Progress) -> Unit,
    ) {
        val start = synchronized(writing) { part.length() }
        val connection = try {
            fetch.open(URI(entry.url).toURL(), if (start > 0) "bytes=$start-" else null, connect)
        } catch (e: DownloadException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw DownloadException.Interrupted("接続できませんでした", e)
        }
        closer.set(connection)
        try {
            // 範囲の指定が通らなければ、続きに書き足さず最初から取り直す
            val resumed = start > 0 && connection.responseCode == HttpURLConnection.HTTP_PARTIAL &&
                connection.getHeaderField("Content-Range")?.startsWith("bytes $start-") == true
            var written = if (resumed) start else 0L
            val job = currentCoroutineContext().job
            synchronized(writing) { job.ensureActive(); FileOutputStream(part, resumed) }.use { out ->
                onProgress(Progress(Progress.Phase.Downloading, written, entry.bytes))
                connection.inputStream.use { input ->
                    val buffer = ByteArray(1 shl 18)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        written += n
                        if (written > entry.bytes) break
                        synchronized(writing) { job.ensureActive(); out.write(buffer, 0, n) }
                        onProgress(Progress(Progress.Phase.Downloading, written, entry.bytes))
                    }
                }
                out.fd.sync()
            }
            if (written > entry.bytes) {
                part.delete()
                throw DownloadException.Corrupt("予定より大きい")
            }
            if (written < entry.bytes) throw DownloadException.Interrupted("$written / ${entry.bytes}")
        } catch (e: DownloadException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            // 書き込みの失敗は、取り直しても直らない
            if (freeBytes() < entry.bytes - part.length()) throw DownloadException.NoSpace(entry.bytes - part.length(), freeBytes())
            throw DownloadException.Interrupted("${part.length()} / ${entry.bytes}", e)
        } finally {
            connection.disconnect()
        }
    }

    /** 端末のファイルを写している間の置き場所。1つずつ行う。 */
    private val incoming get() = File(dir, "import.part")

    /** 前回、写している途中で終わったものを片付ける。写していないときに呼ぶ。 */
    fun tidy() { incoming.delete() }

    /** 写し終えたファイル。 */
    class Incoming internal constructor(val bytes: Long, val sha256: String, val info: ModelInfo)

    /** 端末のファイルを写す。先に先頭を読み、使えないものは写さずに断る。[bytes] が分からなければ 0 以下を渡す。 */
    suspend fun receive(source: InputStream, bytes: Long, onProgress: (Progress) -> Unit = {}): Incoming = withContext(Dispatchers.IO) {
        var head = source.readNBytes(LiteRtFile.HEAD)
        val info = if (GgufFile.looksLike(head)) { head += source.readNBytes(GgufFile.HEAD - head.size); GgufFile.read(head.inputStream()) } else LiteRtFile.read(head)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("保存先を作れませんでした")
        tidy()
        freeBytes().let { if (it < bytes + MARGIN) throw DownloadException.NoSpace(bytes + MARGIN, it) }
        var ok = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            FileOutputStream(incoming).use { out ->
                val buffer = ByteArray(1 shl 20)
                var chunk = head; var n = head.size
                while (n >= 0) {
                    currentCoroutineContext().ensureActive()
                    out.write(chunk, 0, n); digest.update(chunk, 0, n); done += n
                    onProgress(Progress(Progress.Phase.Copying, done, maxOf(bytes, done, 1)))
                    chunk = buffer; n = source.read(buffer)
                }
                out.fd.sync()
            }
            if (bytes > 0 && done != bytes) throw DownloadException.Corrupt("もとのファイルを最後まで読めない")
            ok = true
            Incoming(done, digest.digest().joinToString("") { "%02x".format(it) }, info)
        } finally {
            if (!ok) incoming.delete()
        }
    }

    /** 写し終えたファイルを、[entry] のものとして使えるようにする。 */
    fun adopt(from: Incoming, entry: ModelEntry) {
        require(from.sha256 == entry.sha256 && from.bytes == entry.bytes)
        if (status(entry) == FileStatus.Installed) return tidy()
        part(entry).delete(); file(entry).delete()
        if (!incoming.renameTo(file(entry))) throw IOException("${file(entry).name} に名前を変えられませんでした")
    }

    private suspend fun verify(entry: ModelEntry, part: File, onProgress: (Progress) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        var read = 0L
        part.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                read += n
                onProgress(Progress(Progress.Phase.Verifying, read, entry.bytes))
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != entry.sha256) {
            part.delete()
            throw DownloadException.Corrupt("SHA-256 が一致しない")
        }
    }

    companion object {
        /** 取り終えた後にも残しておく空き。 */
        const val MARGIN = 2_000_000_000L
    }
}

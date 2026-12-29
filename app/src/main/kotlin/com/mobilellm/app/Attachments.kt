package com.mobilellm.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.mobilellm.core.FileKind
import com.mobilellm.core.FileRef
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.UUID
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 利用者にそのまま見せる理由。 */
class AttachException(message: String) : Exception(message)

/** 選ばれたファイルを、モデルに渡せる形にして端末の中へ写す。元のファイルには触らない。 */
class Attachments(private val context: Context) {
    private val dir = File(context.filesDir, "attachments")

    /** [excerpt] は、発言と一緒に見せる文字数の上限。文のない PDF は、最初の [pages] ページを画像として返す。 */
    suspend fun import(uri: Uri, excerpt: Int, pages: Int): List<FileRef> = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val name = name(uri)
        // 種類を教えてくれないアプリもあるので、そのときは拡張子で判断する
        val type = context.contentResolver.getType(uri)?.takeIf { it != "application/octet-stream" }
            ?: if (name.substringAfterLast('.', "").lowercase() in PICTURES) "image/*" else ""
        try {
            when {
                type.startsWith("image/") -> listOf(image(name, ImageDecoder.createSource(context.contentResolver, uri)))
                type == "application/pdf" || name.endsWith(".pdf", ignoreCase = true) -> pdf(uri, name, excerpt, pages)
                else -> listOf(text(name, decode(read(uri)) ?: throw AttachException("「$name」は読めない種類のファイルです。画像、PDF、文字だけのファイルを選んでください。"), excerpt))
            }
        } catch (e: AttachException) {
            throw e
        } catch (e: OutOfMemoryError) {
            throw AttachException("「$name」は大きすぎて読めませんでした。")
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            android.util.Log.w("Harness", "添付を読めない", e)
            throw AttachException("「$name」を読めませんでした。壊れているか、鍵がかかっているかもしれません。")
        }
    }

    /** 使われなくなったファイルを消す。[used] は、記録や入力欄に残っているもの。 */
    suspend fun sweep(used: suspend () -> Set<String>) = holding { withContext(Dispatchers.IO) { used().let { u -> dir.listFiles().orEmpty().filter { it.path !in u }.forEach { it.delete() } } } }

    /** 写したファイルを記録し終えるまでの間、片付けを待たせる。 */
    suspend fun <T> holding(block: suspend () -> T): T = lock.withLock { block() }
    private val lock = Mutex()

    /** PDF の文を取り出す。[PdfRenderer] の文字の読み取りは Android 15 から使える。 */
    suspend fun pdfText(bytes: ByteArray): String? = withContext(Dispatchers.IO) {
        val f = File.createTempFile("web", ".pdf", context.cacheDir)
        try { f.writeBytes(bytes); open(f).use { pdfText(it) }.takeIf { it.isNotBlank() } } catch (e: Exception) { currentCoroutineContext().ensureActive(); null } finally { f.delete() }
    }

    private fun name(uri: Uri): String {
        val shown = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        // 名前もモデルに見せるので、改行や括弧で資料の区切りを偽装させない
        return (shown ?: uri.lastPathSegment ?: "ファイル").filterNot { it.isISOControl() || it in "「」" }.takeLast(60).ifBlank { "ファイル" }
    }

    private fun file(ending: String) = File(dir, UUID.randomUUID().toString() + ending)

    private fun read(uri: Uri): ByteArray = (context.contentResolver.openInputStream(uri) ?: throw AttachException("ファイルを開けませんでした。")).use { it.limited(MAX_TEXT) }

    private fun InputStream.limited(max: Int): ByteArray = readNBytes(max + 1).also { if (it.size > max) throw AttachException("ファイルが大きすぎます。文字だけのファイルは${max / 1_000_000}MBまでです。") }

    /** 縮めて書き直す。向きは直り、撮影した場所などの情報は残らない。 */
    private fun image(name: String, source: ImageDecoder.Source): FileRef {
        val b = ImageDecoder.decodeBitmap(source) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val long = max(info.size.width, info.size.height)
            if (long > SIDE) d.setTargetSize(max(1, info.size.width * SIDE / long), max(1, info.size.height * SIDE / long))
        }
        return save(name, b)
    }

    private fun save(name: String, b: Bitmap): FileRef {
        val out = file(".jpg")
        // 透明な部分が黒くならないよう、白い紙に置く
        val flat = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(flat).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(b, 0f, 0f, null) }
        out.outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        b.recycle(); flat.recycle()
        return FileRef(name, FileKind.Image, out.path)
    }

    private fun text(name: String, body: String, excerpt: Int): FileRef {
        val clean = body.replace("\r\n", "\n").trim()
        if (clean.isEmpty()) throw AttachException("「$name」には文字がありません。")
        val out = file(".txt").apply { writeText(clean) }
        return FileRef(name, FileKind.Text, out.path, if (clean.length <= excerpt) clean else clean.take(excerpt), clean.length)
    }

    private fun open(f: File) = PdfRenderer(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY))

    private suspend fun pdf(uri: Uri, name: String, excerpt: Int, pages: Int): List<FileRef> {
        val copy = File.createTempFile("attach", ".pdf", context.cacheDir)
        try {
            (context.contentResolver.openInputStream(uri) ?: throw AttachException("ファイルを開けませんでした。")).use { i -> copy.outputStream().use { i.copyTo(it) } }
            open(copy).use { pdf ->
                val body = pdfText(pdf)
                if (body.length >= 20 * minOf(pdf.pageCount, MAX_PAGES)) return listOf(text(name, body, excerpt))
                // 紙を写しただけの PDF
                if (pages < 0) throw AttachException("「$name」は文字を取り出せない PDF なので、資料集には入れられません。")
                if (pages < 1) throw AttachException("「$name」は文字を取り出せない PDF です。ほかの添付を外すと、画像として読めます。")
                return (0 until minOf(pages, pdf.pageCount)).map { i ->
                    pdf.openPage(i).use { p ->
                        val scale = SIDE.toFloat() / max(p.width, p.height)
                        val b = Bitmap.createBitmap(max(1, (p.width * scale).toInt()), max(1, (p.height * scale).toInt()), Bitmap.Config.ARGB_8888)
                        p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        save("$name ${i + 1}/${pdf.pageCount}ページ", b)
                    }
                }
            }
        } finally { copy.delete() }
    }

    private suspend fun pdfText(pdf: PdfRenderer): String {
        if (Build.VERSION.SDK_INT < 35) return ""
        val out = StringBuilder()
        for (i in 0 until minOf(pdf.pageCount, MAX_PAGES)) {
            currentCoroutineContext().ensureActive()
            val t = pdf.openPage(i).use { p -> p.textContents.joinToString("\n") { it.text } }.trim()
            if (t.isNotEmpty()) out.append(if (pdf.pageCount > 1) "［${i + 1}ページ］\n" else "").append(t).append('\n')
        }
        return out.toString().trim()
    }

    companion object {
        private const val SIDE = 1280
        private const val MAX_TEXT = 10_000_000
        private const val MAX_PAGES = 300
        private val PICTURES = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "avif")

        /** 文字コードを見分ける。文字のファイルでなければ null。 */
        fun decode(b: ByteArray): String? {
            fun strict(c: Charset, from: Int = 0) = runCatching {
                c.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b, from, b.size - from)).toString()
            }.getOrNull()
            fun starts(vararg x: Int) = b.size >= x.size && x.indices.all { b[it].toInt() and 0xff == x[it] }
            if (starts(0xff, 0xfe)) return strict(Charsets.UTF_16LE, 2)
            if (starts(0xfe, 0xff)) return strict(Charsets.UTF_16BE, 2)
            if (b.take(8000).any { it.toInt() == 0 }) return null
            return strict(Charsets.UTF_8, if (starts(0xef, 0xbb, 0xbf)) 3 else 0) ?: strict(Charset.forName("windows-31j"))
        }
    }
}

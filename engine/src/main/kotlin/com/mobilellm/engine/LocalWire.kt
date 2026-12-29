package com.mobilellm.engine

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** 推論エンジンとの間の、1回分の接続。 */
interface Wire : Closeable {
    val input: InputStream
    val output: OutputStream
}

/** 端末の中のファイルを使う接続。このアプリの中だけで通じ、ネットワークには出ない。 */
internal class LocalWire(file: File) : Wire {
    private val socket = LocalSocket().apply { try { connect(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM)) } catch (e: Exception) { close(); throw e } }
    override val input: InputStream get() = socket.inputStream
    override val output: OutputStream get() = socket.outputStream

    /** 閉じるだけでは、読み込みを待っている側が起きない。 */
    override fun close() {
        runCatching { socket.shutdownInput() }; runCatching { socket.shutdownOutput() }
        socket.close()
    }
}

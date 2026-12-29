import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.inject.Inject
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mobilellm.engine"
    compileSdk = 35
    defaultConfig { minSdk = 34 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions.unitTests.all { it.useJUnitPlatform() }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

/**
 * llama.cpp の配布元が作った Android 版を取得し、要る部品だけをアプリに入れる。
 * 中身は SHA-256 で固定する。デバッグ用の情報が9割を占めるので取り除く（NDK は要らない）。
 */
abstract class FetchLlama @Inject constructor(private val archives: ArchiveOperations) : DefaultTask() {
    @get:Input abstract val build: Property<String>
    @get:Input abstract val sha256: Property<String>
    @get:Internal abstract val cache: DirectoryProperty
    @get:OutputDirectory abstract val libs: DirectoryProperty

    @TaskAction fun run() {
        val name = "llama-${build.get()}-bin-android-arm64.tar.gz"
        val file = cache.get().asFile.apply { mkdirs() }.resolve(name)
        if (!file.isFile || hash(file) != sha256.get()) {
            val part = File(file.path + ".part")
            URI("https://github.com/ggml-org/llama.cpp/releases/download/${build.get()}/$name").toURL().openStream().use { i -> part.outputStream().use { i.copyTo(it) } }
            check(hash(part) == sha256.get()) { "$name の SHA-256 が一致しません" }
            file.delete(); check(part.renameTo(file))
        }
        val to = libs.get().dir("arm64-v8a").asFile.apply { deleteRecursively(); mkdirs() }
        val wanted = Regex("lib(llama|llama-common|llama-server-impl|mtmd|ggml|ggml-base|ggml-cpu-.+)\\.so")
        archives.tarTree(archives.gzip(file)).visit {
            if (isDirectory) return@visit
            // 「lib○○.so」という名前のものだけが、実行できる場所に置かれる
            val out = if (this.name == "llama-server") "libllama-server.so" else this.name.takeIf(wanted::matches)
            if (out != null) to.resolve(out).writeBytes(strip(open().use { it.readBytes() }))
        }
        check(to.resolve("libllama-server.so").isFile && to.list()!!.count { it.startsWith("libggml-cpu-") } > 0) { "$name の中身が予定と違います" }
    }

    private fun hash(f: File) = MessageDigest.getInstance("SHA-256").also { d -> f.inputStream().use { i -> val b = ByteArray(1 shl 20); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n) } } }.digest().joinToString("") { "%02x".format(it) }

    /** 実行に使わない区画（デバッグ情報など）を除いた ELF を作る。使う区画の位置は変えない。 */
    private fun strip(elf: ByteArray): ByteArray {
        val b = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN)
        check(b.getInt(0) == 0x464c457f && elf[4].toInt() == 2) { "64ビットの ELF ではありません" }
        fun short(at: Int) = b.getShort(at).toInt() and 0xffff
        fun at(offset: Int) = b.getLong(offset).toInt()
        val sections = List(short(60)) { at(40) + 64 * it }
        val names = at(sections[short(62)] + 24)
        fun name(s: Int): String { val from = names + b.getInt(s); var to = from; while (elf[to].toInt() != 0) to++; return String(elf, from, to - from) }
        val kept = sections.withIndex().filter { (i, s) -> i == 0 || b.getLong(s + 8) and 2L != 0L }
        // 記号の表は区画の番号を持つ。残す区画が先頭に並んでいれば、番号は変わらない
        check(kept.withIndex().all { (i, s) -> s.index == i }) { "区画の並びが予定と違います" }
        val end = List(short(56)) { at(32) + 56 * it }.filter { b.getInt(it) == 1 }.maxOf { at(it + 8) + at(it + 32) }
        val text = ByteArrayOutputStream().apply { write(0) }
        fun add(n: String) = text.size().also { text.write(n.toByteArray()); text.write(0) }
        val labels = kept.map { (i, s) -> if (i == 0) 0 else add(name(s)) }
        val own = add(".shstrtab")
        val table = (end + text.size() + 7) / 8 * 8
        val out = ByteBuffer.allocate(table + 64 * (kept.size + 1)).order(ByteOrder.LITTLE_ENDIAN)
        out.put(elf, 0, end).put(text.toByteArray())
        kept.forEachIndexed { i, (_, s) -> out.position(table + 64 * i); out.put(elf, s, 64); out.putInt(table + 64 * i, labels[i]) }
        val h = table + 64 * kept.size
        out.putInt(h, own); out.putInt(h + 4, 3); out.putLong(h + 24, end.toLong()); out.putLong(h + 32, text.size().toLong()); out.putLong(h + 48, 1)
        out.putLong(40, table.toLong()); out.putShort(60, (kept.size + 1).toShort()); out.putShort(62, kept.size.toShort())
        return out.array()
    }
}
val fetchLlama = tasks.register<FetchLlama>("fetchLlama") {
    build.set("b13792")
    sha256.set("18b2a88c56a07e60f04697478a1e1276194bbaf8d11e6c0248e5db6bf22212c2")
    cache.set(rootProject.layout.projectDirectory.dir(".cache"))
}
androidComponents.onVariants { v ->
    v.sources.jniLibs?.addGeneratedSourceDirectory(fetchLlama, FetchLlama::libs)
}

dependencies {
    api(project(":core"))
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

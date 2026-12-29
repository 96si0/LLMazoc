plugins {
    id("com.android.application") version "8.8.0" apply false
    id("com.android.library") version "8.8.0" apply false
    id("org.jetbrains.kotlin.android") version "2.4.0" apply false
    id("org.jetbrains.kotlin.jvm") version "2.4.0" apply false
}

// 会話やメモを外に送らないことを作りで守る（設計書10章）。通信のコードは、モデルを取る models と、Web を調べる web だけに置く
val checkNoNetwork by tasks.registering {
    val sources = fileTree(rootDir) {
        include("*/src/main/**/*.kt")
        exclude("models/**", "web/**", "bench/**", "app/src/main/kotlin/com/mobilellm/app/DownloadService.kt",
            // 端末の中のプロセスと話すだけで、ネットワークには出ない
            "engine/src/main/kotlin/com/mobilellm/engine/LocalWire.kt")
    }
    inputs.files(sources)
    val stamp = layout.buildDirectory.file("no-network.txt").also { outputs.file(it) }
    doLast {
        val banned = Regex("""\b(java\.net\.|javax\.net\.|android\.webkit|openConnection|openStream\(|Socket\(|okhttp|io\.ktor)""")
        val found = sources.files.flatMap { f -> f.readLines().mapIndexedNotNull { i, l -> if (banned.containsMatchIn(l)) "$f:${i + 1}: $l" else null } }
        check(found.isEmpty()) { "通信のコードは models と web だけに置く:\n" + found.joinToString("\n") }
        stamp.get().asFile.writeText("ok")
    }
}
subprojects { tasks.matching { it.name == "preBuild" || it.name == "test" }.configureEach { dependsOn(checkNoNetwork) } }

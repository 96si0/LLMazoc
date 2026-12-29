import java.util.Properties
import java.util.zip.ZipFile
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mobilellm.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.mobilellm.app"
        minSdk = 34
        targetSdk = 35
        versionCode = 3
        versionName = "1.1.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    // 署名の鍵はリポジトリの外に置く。なければ、署名のない APK ができる
    val signing = File(System.getProperty("user.home"), ".android/llmazoc/signing.properties").takeIf { it.isFile }?.let { f -> Properties().apply { f.reader().use { load(it) } } to f.parentFile }
    if (signing != null) signingConfigs.create("release") {
        val (p, dir) = signing
        storeFile = dir.resolve(p.getProperty("file")); storePassword = p.getProperty("password"); keyAlias = p.getProperty("alias"); keyPassword = p.getProperty("password")
    }
    buildTypes.getByName("release") {
        signingConfig = signingConfigs.findByName("release")
        // 開発用の版を消さずに、配布用の版を試すため（-Ptrial）
        if (providers.gradleProperty("trial").isPresent) applicationIdSuffix = ".trial"
    }
    // Google Play 向けの、中身を読めない依存関係の情報は付けない
    dependenciesInfo { includeInApk = false; includeInBundle = false }
    // llama.cpp の実行ファイルは、端末に取り出して置かないと起動できない
    packaging { jniLibs { useLegacyPackaging = true } }
    // 端末での確認には、計測アプリと同じ問題を使う
    sourceSets["debug"].assets.srcDir("../bench/app/src/main/assets")
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

/** ライブラリの配布物に入っている第三者の表記を取り出し、アプリに載せる。一覧にない部品があれば、ビルドを止める。 */
abstract class CollectNotices : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) abstract val archives: ConfigurableFileCollection
    @get:Input abstract val modules: SetProperty<String>
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val list: RegularFileProperty
    @get:OutputDirectory abstract val out: DirectoryProperty

    @TaskAction fun run() {
        val known = list.get().asFile.readLines().filter { it.isNotBlank() }.flatMap { it.split('\t')[6].split(',') }.filter { it.isNotEmpty() }
        val missing = modules.get().filterNot { m -> known.any { if (it.endsWith(".")) m.startsWith(it) else m.substringBefore(':') == it } }
        check(missing.isEmpty()) { "assets/licenses/components.tsv に載っていない部品があります: $missing" }
        val to = out.get().dir("licenses").asFile.apply { deleteRecursively(); mkdirs() }
        for (name in listOf("litertlm-android", "litert-api")) {
            val aar = archives.files.single { it.name.startsWith("$name-") }
            ZipFile(aar).use { z ->
                to.resolve("$name.txt").writeText(listOf("LICENSE", "THIRD_PARTY_NOTICE.txt").joinToString("\n\n") { n -> z.getInputStream(checkNotNull(z.getEntry(n)) { "$aar に $n がありません" }).use { it.readBytes().decodeToString() } })
            }
        }
    }
}
androidComponents.onVariants { v ->
    val notices = tasks.register<CollectNotices>("collect${v.name.replaceFirstChar { it.uppercase() }}Notices") {
        val parts = v.runtimeConfiguration.incoming
        archives.from(parts.artifactView { attributes { attribute(Attribute.of("artifactType", String::class.java), "aar") }; componentFilter { it is ModuleComponentIdentifier && it.group.startsWith("com.google.ai.edge") } }.files)
        modules.set(parts.resolutionResult.rootComponent.map { root ->
            val seen = LinkedHashSet<ResolvedComponentResult>(); val next = ArrayDeque(listOf(root))
            while (next.isNotEmpty()) { val c = next.removeFirst(); if (seen.add(c)) c.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { next += it.selected } }
            seen.mapNotNull { c -> (c.id as? ModuleComponentIdentifier)?.let { "${it.group}:${it.module}" } }.toSet()
        })
        list.set(layout.projectDirectory.file("src/main/assets/licenses/components.tsv"))
    }
    v.sources.assets?.addGeneratedSourceDirectory(notices, CollectNotices::out)
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":core"))
    implementation(project(":engine"))
    implementation(project(":models"))
    implementation(project(":data"))
    implementation(project(":tools"))
    implementation(project(":web"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // 数式を描く。端末の中だけで動き、ブラウザーの部品を使わない
    implementation("io.github.erweixin:ratex-android:0.1.16")
}

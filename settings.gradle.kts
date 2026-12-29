pluginManagement {
    // LiteRT-LM 0.21.0 は Java 25 形式のクラスを含むため、AGP 付属より新しい D8 を使う
    buildscript {
        repositories { google(); mavenCentral() }
        dependencies { classpath("com.android.tools:r8:9.6.3") }
    }
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "MobileLlmHarness"
include(":core", ":engine", ":models", ":data", ":tools", ":web", ":app")

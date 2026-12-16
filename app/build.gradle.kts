import org.gradle.api.tasks.Copy

plugins { id("com.android.application") }
android {
    namespace = "dev.anmeplak.agent"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.anmeplak.agent"
        minSdk = 26
        targetSdk = 35
        // Sequential release number: bump by 1 every release; APK named after it.
        versionCode = 4
        versionName = "0.4.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    buildTypes { release { isMinifyEnabled = false } }
    packaging { jniLibs { useLegacyPackaging = true } }
}

// APK filename: agent-computer-<versionCode>.apk (keep number in sync with versionCode)
val renameApk = tasks.register<Copy>("renameApk") {
    from(layout.buildDirectory.dir("outputs/apk/debug"))
    include("app-debug.apk")
    into(layout.buildDirectory.dir("outputs/apk/debug"))
    rename { "agent-computer-4.apk" }
    doLast {
        file(layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")).delete()
    }
}
tasks.matching { it.name == "assembleDebug" }.configureEach { finalizedBy(renameApk) }

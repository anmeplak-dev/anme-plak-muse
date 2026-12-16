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
tasks.matching { it.name == "assembleDebug" }.configureEach {
    doLast {
        val dir = layout.buildDirectory.dir("outputs/apk/debug").get().asFile
        val src = java.io.File(dir, "app-debug.apk")
        val dst = java.io.File(dir, "agent-computer-4.apk")
        if (src.exists()) {
            dst.delete()
            src.renameTo(dst)
        }
    }
}

plugins { id("com.android.application") }

android {
    namespace = "dev.anmeplak.agent"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.anmeplak.agent"
        minSdk = 26
        targetSdk = 35
        // Sequential release number: bump by 1 every release; APK named after it.
        versionCode = 11
        versionName = "0.11.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    buildTypes { release { isMinifyEnabled = false } }
    packaging { jniLibs { useLegacyPackaging = true } }
}

// APK filename base: agent-computer-<versionCode> (keep number in sync with versionCode)
base { archivesName.set("agent-computer-11") }

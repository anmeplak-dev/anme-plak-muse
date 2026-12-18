plugins { id("com.android.application") }

// Stable signing: decode the fixed keystore committed in the repo so every
// build is signed with the same key and updates install over the old version.
val ksFile = file("debug.keystore")
val ksB64 = rootProject.file("debug-keystore.b64.txt")
if (ksB64.exists()) {
    try { ksFile.writeBytes(java.util.Base64.getMimeDecoder().decode(ksB64.readText().trim())); println("::error::KS_OK size=" + ksFile.length()) } catch (e: Exception) { println("::error::KS_FAIL " + e) }
}

android {
    namespace = "dev.anmeplak.agent"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.anmeplak.agent"
        minSdk = 26
        targetSdk = 35
        // Sequential release number: bump by 1 every release; APK named after it.
        versionCode = 12
        versionName = "0.12.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    signingConfigs {
        create("stable") {
            storeFile = ksFile
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("stable") }
        release { isMinifyEnabled = false }
    }
    packaging { jniLibs { useLegacyPackaging = true } }
}

// APK filename base: agent-computer-<versionCode> (keep number in sync with versionCode)
base { archivesName.set("agent-computer-12") }

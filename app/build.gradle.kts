import java.util.Base64
plugins { id("com.android.application") }

val ksFile = file("debug.keystore")
val ksB64 = rootProject.file("debug-keystore.b64.txt")
if (ksB64.exists()) {
    ksFile.writeBytes(Base64.getMimeDecoder().decode(ksB64.readText().trim()))
}

android {
    namespace = "dev.anmeplak.agent"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.anmeplak.agent"
        minSdk = 26
        targetSdk = 35
        versionCode = 22
        versionName = "0.22.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    signingConfigs {
        getByName("debug") {
            storeFile = ksFile
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes { release { isMinifyEnabled = false } }
    packaging { jniLibs { useLegacyPackaging = true } }
}
base { archivesName.set("agent-computer-22") }

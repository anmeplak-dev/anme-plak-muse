plugins { id("com.android.application") }

// Stable debug signing: decode the committed debug keystore (debug only,
// public repo, standard android/debugkey passwords) so upgrades install
// over the old app without uninstalling.
val debugKeystore = layout.buildDirectory.file("debug.p12").get().asFile
val decodeDebugKeystore by tasks.registering {
    val src = rootProject.file("debug-keystore.b64.txt")
    inputs.file(src)
    outputs.file(debugKeystore)
    doLast {
        debugKeystore.parentFile.mkdirs()
        val b64 = src.readText().replace("\\s".toRegex(), "")
        debugKeystore.writeBytes(java.util.Base64.getDecoder().decode(b64))
    }
}
tasks.named("preBuild") { dependsOn(decodeDebugKeystore) }

android {
    namespace = "dev.anmeplak.agent"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.anmeplak.agent"
        minSdk = 26
        targetSdk = 35
        // Sequential release number: bump by 1 every release; APK named after it.
        versionCode = 5
        versionName = "0.5.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    signingConfigs {
        getByName("debug") {
            storeFile = debugKeystore
            storeType = "PKCS12"
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes { release { isMinifyEnabled = false } }
    packaging { jniLibs { useLegacyPackaging = true } }
}

// APK filename base: agent-computer-<versionCode> (keep number in sync with versionCode)
base { archivesName.set("agent-computer-5") }

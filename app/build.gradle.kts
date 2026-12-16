plugins { id("com.android.application") }

// Sequential release number: bump by 1 every release. APK is named after it.
val appVersionCode = 4

android {
    namespace = "dev.anmeplak.agent"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.anmeplak.agent"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = "0.4.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    buildTypes { release { isMinifyEnabled = false } }
    packaging { jniLibs { useLegacyPackaging = true } }
}

// APK filename carries the sequential versionCode: agent-computer-<versionCode>.apk
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            output.outputFileName.set("agent-computer-$appVersionCode.apk")
        }
    }
}

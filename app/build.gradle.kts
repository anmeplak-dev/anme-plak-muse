plugins { id("com.android.application") }
android {
    namespace = "dev.anmeplak.agent"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.anmeplak.agent"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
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
            output.outputFileName.set("agent-computer-${variant.versionCode.get()}.apk")
        }
    }
}

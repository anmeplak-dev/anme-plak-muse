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
extensions.configure<com.android.build.api.variant.ApplicationAndroidComponentsExtension> {
    onVariants(selector().all()) { variant ->
        variant.outputs.forEach { output ->
            output.outputFileName.set("agent-computer-4.apk")
        }
    }
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rcc.birdview"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.rcc.birdview"
        minSdk = 28          // the Tiago EV's stereo is Android 9
        targetSdk = 28
        versionCode = 94
        versionName = "0.42.4"
    }
    // Signed with Android's public platform test key, which the stereo's maker signed the whole unit with
    // (SHA-1 27:19:6E:38:...:3D:FA, checked on the unit). With android.uid.system in the manifest that makes this a
    // system app, which it must be to switch the stock 360 app off and on (see Handover.kt). The key is public.
    signingConfigs {
        create("platform") {
            storeFile = file("../keys/platform.p12")
            storeType = "pkcs12"
            storePassword = "android"
            keyAlias = "platform"
            keyPassword = "android"
        }
    }
    buildTypes {
        debug { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("platform") }
        // For trying the app on a virtual device, with a recording in place of the cameras: an
        // ordinary app under another name (a virtual device has another platform key, so the system-app build
        // cannot be installed there). Never for the stereo.
        create("sim") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".sim"
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // the lookup tables are read straight into memory: no use packing them a second time
    androidResources { noCompress += listOf("f32", "rgba", "u32", "u8") }
    lint { checkReleaseBuilds = false; abortOnError = false }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

// only for the tests that run on a computer (the app itself uses no libraries)
dependencies { testImplementation("junit:junit:4.13.2") }

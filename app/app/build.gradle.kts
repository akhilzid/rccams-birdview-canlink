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
        versionCode = 102
        versionName = "0.45.3"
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
    androidResources {
        noCompress += listOf("f32", "rgba", "u32", "u8")
        // -PleanPack: the package without the data (56 of its 59 MB): the tables then come from a data set placed on
        // the stereo (tools/pack_push.py, docs/data-set.md). Without the flag the package carries its data, as before.
        if (project.hasProperty("leanPack")) ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:<dir>_*:!CVS:!thumbs.db:!picasa.ini:!*~:<dir>pack"
    }
    lint { checkReleaseBuilds = false; abortOnError = false }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

// only for the tests that run on a computer (the app itself uses no libraries)
dependencies { testImplementation("junit:junit:4.13.2") }

// -PleanPack changes what goes into the package; Gradle does not see that by itself and would reuse the assets of the
// build before (seen 19 Dec 2026: a "lean" package of 59 MB right after a full one).
tasks.matching { (it.name.startsWith("merge") && it.name.endsWith("Assets")) || it.name.startsWith("package") }.configureEach {
    inputs.property("leanPack", project.hasProperty("leanPack"))
}

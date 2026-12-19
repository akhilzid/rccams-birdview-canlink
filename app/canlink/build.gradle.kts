plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// "CAN Link": takes the place of the stereo's Car app. It reads the CAN adapter's serial line itself, decodes the
// adapter's own messages and the car's raw bus messages (the adapter's added sniffer), shows door and climate
// information, records the bus for a drive, and hands the car's signals to the bird view app.
android {
    namespace = "com.rcc.canlink"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.rcc.canlink"
        minSdk = 28          // the Tiago EV's stereo is Android 9
        targetSdk = 28
        versionCode = 68
        versionName = "0.23.3"
    }
    // The same key as the bird view app (Android's public platform test key, which this stereo is signed with):
    // as a system app it may keep the stereo's own car service off the adapter's serial line.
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
        // For trying the app on a virtual device, fed from a recording of the adapter's line: an
        // ordinary app under another name (a virtual device has another platform key). Never for the stereo.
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
    lint { checkReleaseBuilds = false; abortOnError = false }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies { testImplementation("junit:junit:4.13.2") }

// The adapter update tools (src/adapterTools, with their tests in src/adapterToolsTest) are the owner's own and not
// published: built in when the folders are there, and CAN Link works without them (see AdapterTools).
if (file("src/adapterTools").exists()) android.sourceSets["main"].java.srcDir("src/adapterTools/java")
if (file("src/adapterToolsTest").exists()) android.sourceSets["test"].apply { java.srcDir("src/adapterToolsTest/java"); resources.srcDir("src/adapterToolsTest/resources") }

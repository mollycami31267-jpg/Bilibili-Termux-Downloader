plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.dayue.bilidownloader"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.dayue.bilidownloader"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "1.3"

        // Dayue's phone (Huawei LYA-AL00) is arm64; shipping one ABI keeps
        // the APK much smaller because youtubedl-android bundles Python/FFmpeg.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // youtubedl-android executes bundled native binaries
            // (libpython.so / libffmpeg.so), so they must be extracted.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    val youtubedlAndroid = "0.18.1"
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroid")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroid")
    implementation("com.google.zxing:core:3.5.3")
}

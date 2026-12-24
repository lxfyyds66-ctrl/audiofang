import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.audiofang.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.audiofang.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 53
        versionName = "1.6.10"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }


    packaging {
        jniLibs {
            // 关键：youtubedl-android 需要 .so 被真实解压到磁盘才能复制并执行
            useLegacyPackaging = true
        }
    }
    signingConfigs {
        // 签名机密不入库：从项目根目录的 keystore.properties 读取（已在 .gitignore 中排除）。
        // 协作方没有该文件时自动退回 debug 签名，工程依然可以正常构建与调试。
        if (rootProject.file("keystore.properties").exists()) {
            val kp = Properties().apply {
                rootProject.file("keystore.properties").inputStream().use { load(it) }
            }
            create("release") {
                storeFile = rootProject.file(kp.getProperty("storeFile"))
                storePassword = kp.getProperty("storePassword")
                keyAlias = kp.getProperty("keyAlias")
                keyPassword = kp.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            val rc = signingConfigs.findByName("release")
            signingConfig = rc ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}




dependencies {
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    // youtubedl-android: yt-dlp + ffmpeg + aria2c 的 Android 封装
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:aria2c:0.18.1")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // 播放页：MediaSessionService + ExoPlayer。1.4.1 的 minCompileSdk=34，
    // 与本工程 compileSdk 34 / AGP 8.2.0 匹配；1.5.x 起要求 compileSdk 35，不能升。
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")
    // 自定义媒体通知样式（DecoratedMediaCustomViewStyle）在这里；
    // 它原本只是 media3-session 的传递依赖，不显式声明进不了编译类路径
    implementation("androidx.media:media:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit:6.0.4")
    implementation("com.google.zxing:core:3.5.3")
}


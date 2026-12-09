import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 視訊來電推播（FCM）需要 Firebase 設定檔 app/google-services.json（從 Firebase 主控台下載，不進版控）。
// 沒有這個檔也能建置，只是收不到視訊來電推播（機器人仍會在每分鐘的心跳看到來電）。
if (file("google-services.json").exists()) apply(plugin = "com.google.gms.google-services")

android {
    namespace = "tw.neara.robot"
    compileSdk = 34

    defaultConfig {
        applicationId = "tw.neara.robot"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        // 雲端後端網址（Cloud Functions）。空字串＝只在本機運作，不上傳。
        buildConfigField("String", "DEFAULT_BACKEND_URL", "\"https://neara-api.wangzheqi95.workers.dev\"") // Cloudflare Workers 版後端；改回 Firebase 版填 https://asia-east1-neara-care.cloudfunctions.net/api
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    androidResources { noCompress += listOf("task", "tflite") }
}

// 不指定 JDK 版本（toolchain）：用 Android Studio 附的 Java（21）編譯，輸出成 Java 17 相容的位元碼（上面的 compileOptions／jvmTarget）

dependencies {
    implementation(project(":core"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("com.google.mediapipe:tasks-vision:0.10.14")
    implementation("com.alphacephei:vosk-android:0.3.75@aar")              // 離線喚醒詞（一直在聽）
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("androidx.health.connect:connect-client:1.1.0-alpha07") // 智慧手錶（Health Connect）
    implementation(platform("com.google.firebase:firebase-bom:33.5.1"))
    implementation("com.google.firebase:firebase-messaging")             // 視訊來電響鈴
    implementation("io.agora.rtc:full-sdk:4.3.2")                         // 視訊通話（Agora）
    implementation("com.squareup.okhttp3:okhttp:4.12.0")                  // 即時語音（Gemini Live）用的 WebSocket
}

// 第一次建置時自動下載姿勢辨識模型（約 5.5 MB）到 assets
val downloadPoseModel by tasks.registering {
    val out = file("src/main/assets/pose_landmarker_lite.task")
    outputs.file(out)
    onlyIf { !out.exists() }
    doLast {
        out.parentFile.mkdirs()
        URL("https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task")
            .openStream().use { input -> out.outputStream().use { input.copyTo(it) } }
    }
}
// 人臉辨識用的臉部特徵點模型（Google MediaPipe，Apache 2.0，約 3.6 MB）
val downloadFaceModel by tasks.registering {
    val out = file("src/main/assets/face_landmarker.task")
    outputs.file(out)
    onlyIf { !out.exists() }
    doLast {
        out.parentFile.mkdirs()
        URL("https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/1/face_landmarker.task")
            .openStream().use { input -> out.outputStream().use { input.copyTo(it) } }
    }
}
// 確認「是不是人」：多類別人像分割模型（Google MediaPipe Selfie Multiclass，約 16 MB）
val downloadSegModel by tasks.registering {
    val out = file("src/main/assets/selfie_multiclass_256x256.tflite")
    outputs.file(out)
    onlyIf { !out.exists() }
    doLast {
        out.parentFile.mkdirs()
        URL("https://huggingface.co/litert-community/MediaPipe-ImageSegmenter-Selfie-Multiclass/resolve/main/selfie_multiclass_256x256.tflite")
            .openStream().use { input -> out.outputStream().use { input.copyTo(it) } }
    }
}
// 離線語音：Vosk 中文小模型（Apache 2.0，約 42 MB）。解壓到 assets/model-cn，並寫 uuid（模型版本，換版本時機器人會重新解壓）
val downloadVoskModel by tasks.registering {
    val dir = file("src/main/assets/model-cn")
    outputs.dir(dir)
    onlyIf { !file("src/main/assets/model-cn/uuid").exists() }
    doLast {
        val zip = layout.buildDirectory.file("tmp/vosk-cn.zip").get().asFile
        zip.parentFile.mkdirs()
        URL("https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip").openStream().use { input -> zip.outputStream().use { input.copyTo(it) } }
        delete(dir)
        copy {
            from(zipTree(zip))
            into(dir)
            eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray()) } // 去掉最外層資料夾
            includeEmptyDirs = false
        }
        file("src/main/assets/model-cn/uuid").writeText("vosk-model-small-cn-0.22")
    }
}
tasks.named("preBuild") { dependsOn(downloadPoseModel, downloadFaceModel, downloadSegModel, downloadVoskModel) }

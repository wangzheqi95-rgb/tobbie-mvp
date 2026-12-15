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
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))                  // 離線喚醒詞（一直在聽）：sherpa-onnx 關鍵詞偵測，建置時下載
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
// 離線喚醒詞：sherpa-onnx 關鍵詞偵測（Apache 2.0）。函式庫（.aar，約 58 MB，含各種 CPU 的原生程式）下載到 libs/
val sherpaVersion = "2.0.4"
val sherpaAar = file("libs/sherpa-onnx-$sherpaVersion.aar")
val downloadSherpaAar by tasks.registering {
    outputs.file(sherpaAar)
    onlyIf { !sherpaAar.exists() }
    doLast {
        sherpaAar.parentFile.mkdirs()
        URL("https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar")
            .openStream().use { input -> sherpaAar.outputStream().use { input.copyTo(it) } }
    }
}
// 喚醒詞模型：WenetSpeech 中文 3.3M（模型說明寫 Apache 2.0；商用前要再確認訓練資料的授權）。只取用得到的 4 個檔（約 5.7 MB）到 assets/kws
val downloadKwsModel by tasks.registering {
    val dir = file("src/main/assets/kws")
    outputs.dir(dir)
    onlyIf { !file("src/main/assets/kws/keywords.txt").exists() }
    doLast {
        val name = "sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01"
        val tar = layout.buildDirectory.file("tmp/kws.tar.bz2").get().asFile
        tar.parentFile.mkdirs()
        URL("https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/$name.tar.bz2").openStream().use { input -> tar.outputStream().use { input.copyTo(it) } }
        delete(dir)
        val pick = mapOf(
            "tokens.txt" to "tokens.txt",
            "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx" to "encoder.int8.onnx",
            "decoder-epoch-12-avg-2-chunk-16-left-64.onnx" to "decoder.onnx",
            "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx" to "joiner.int8.onnx",
        )
        copy {
            from(tarTree(resources.bzip2(tar)))
            include(pick.keys.map { "$name/$it" })
            eachFile { relativePath = RelativePath(true, pick.getValue(relativePath.lastName)) }
            includeEmptyDirs = false
            into(dir)
        }
        // 預設關鍵詞檔（實際用的在 WakeListener 依機器人名字產生）
        file("src/main/assets/kws/keywords.txt").writeText("x iǎo ān @小安\nj iù m ìng @救命\n")
    }
}
// 舊的 Vosk 模型（改用 sherpa-onnx 後不用了，約 42 MB）：留在電腦上的話會被打包進 App，先刪掉
val removeVoskModel by tasks.registering {
    val old = file("src/main/assets/model-cn")
    onlyIf { old.exists() }
    doLast { delete(old) }
}
tasks.named("preBuild") { dependsOn(downloadPoseModel, downloadFaceModel, downloadSegModel, downloadSherpaAar, downloadKwsModel, removeVoskModel) }

// 純 Kotlin 核心邏輯（跌倒偵測、miIO 協定、事件紀錄）：不依賴 Android，可在電腦上直接測試
plugins {
    id("org.jetbrains.kotlin.jvm")
}
// 不指定 JDK 版本（toolchain），用電腦上現有的 Java（17 以上都可以）；輸出 Java 17 相容的位元碼
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    kotlinOptions { jvmTarget = "17" }
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.cryptobot.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.cryptobot.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 421
        versionName = "7.18.12"
        // R392 «ДИЕТА APK»: onnxruntime-android тащит .so под 4 ABI (~73.5 МБ
        // из 80 МБ релиза!). Боевое устройство — arm64; x86/x86_64 — эмуляторы,
        // armeabi-v7a — 32-битный архив. Оставляем только arm64-v8a:
        // APK 76.9 МБ → ~21 МБ. Возврат ABI = одна строка сюда.
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        create("release") {
            val ks = rootProject.file("release.keystore")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("CRYPTOBOT_STORE_PASSWORD") ?: ""
                keyAlias = "cryptobot"
                keyPassword = System.getenv("CRYPTOBOT_KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (rootProject.file("release.keystore").exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
            // R397 «БЫСТРАЯ ИТЕРАЦИЯ»: debug подписан релизным ключом — SIM-APK
            // ставится поверх установленного как обычное обновление (сертификат
            // канонический), а сборка идёт без R8/shrinkResources (экономия
            // ~50–60% времени против release). BuildConfig.DEBUG в коде не
            // используется — поведение идентично релизу.
            if (rootProject.file("release.keystore").exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":engine-core"))
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // R354: WebViewAssetLoader для Case HQ — origin appassets даёт полноценный
    // Web Storage/IndexedDB «Ответов» дела внутри WebView
    implementation("androidx.webkit:webkit:1.8.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    // R46: чистые JVM-тесты накопителя результативности (ScannerPerfStats.CumPerf
    // сериализуется через org.json — на JVM нужна реальная реализация, не android-заглушка)
    testImplementation("org.json:json:20240303")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.20.0")
}

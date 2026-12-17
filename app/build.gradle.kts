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
        versionCode = 428
        versionName = "7.18.19"
        // Единственное боевое ABI устройства Ali. Server-only код и неиспользуемые
        // зависимости исключаются из APK на этапе R8, а не из общего engine-core.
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
            // CI публикует именно debug, подписанный релизным ключом. Поэтому
            // shrinking обязателен именно здесь: иначе в APK остаются VPS-only
            // execution-классы, старые экраны и весь каталог extended-иконок.
            // AGP отключает оптимизации R8 у debuggable-сборок; production-вариант
            // должен быть неdebuggable, иначе assume-правила viewer не работают.
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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

    testImplementation("junit:junit:4.13.2")
    // R46: чистые JVM-тесты накопителя результативности (ScannerPerfStats.CumPerf
    // сериализуется через org.json — на JVM нужна реальная реализация, не android-заглушка)
    testImplementation("org.json:json:20240303")
}

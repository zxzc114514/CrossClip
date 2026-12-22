plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.crossclip.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.crossclip.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 25
        versionName = "2.1.1"
        resourceConfigurations += listOf("zh", "en")
    }

    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        buildConfig = true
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
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")

    // Android Keystore 硬件保护加密存储
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // 纯离线轻量二维码扫描（无 GMS 依赖，适配国产安卓 ROM）
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // OkHttp 用于 HTTP 与 SSE 长连接客户端
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Shizuku 核心 API 与 Provider
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // LSPosed HiddenApiBypass: 绕过 Android 10+ 对隐藏 AIDL 接口的反射限制
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

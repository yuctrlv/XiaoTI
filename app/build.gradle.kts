// app 模块构建配置
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.xiaoti.auto"
    compileSdk = 36

    defaultConfig {
        // 安装到手机后的包名用「小替」的拼音；源码目录/namespace 还是老名字，
        // 避免为了改个显示名把几十个文件的 package 全搬一遍。
        applicationId = "com.xiaoti.auto"
        // minSdk 26：Shizuku 13.1.x 只在 minSdk=23 时才强制 core library desugaring，
        // 提到 26 可以省掉 desugar_jdk_libs 依赖，构建更干净。
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.00"
        // OpenCV 的 AAR 带全 ABI 的 .so，不裁的话 APK 会到 200MB；
        // 手机实际只有 arm64/armv7，留这两个就够，模拟器用 x86 镜像时再加回来。
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // 签名配置：优先用工程内的 debug keystore（部分环境 C:\Users\<user>\.android 不可写），
    // 没有这个文件就退回 AGP 默认的 debug 签名，保证 clone 下来的人不用额外准备什么也能编。
    val localDebugKeystore = rootProject.file(".keystore/debug.keystore")
    signingConfigs {
        if (localDebugKeystore.exists()) {
            getByName("debug") {
                storeFile = localDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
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

    buildFeatures {
        compose = true
        // 包名和源码 namespace 不同，代码里要用 BuildConfig.APPLICATION_ID 拼 Shizuku 的 ComponentName
        buildConfig = true
        // Shizuku 的 UserService 走 binder 通信，需要 AIDL 生成 Stub
        aidl = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.2")
    implementation("androidx.activity:activity-compose:1.10.1")

    // Compose BOM 统一版本，下面的 compose 依赖不写版本号
    val composeBom = platform("androidx.compose:compose-bom:2025.09.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.compose.ui:ui")
    // 页面切换的滑动/淡入淡出。BOM 管版本
    implementation("androidx.compose.animation:animation")
    // 模板识图：用户上传一张按钮/图标的小图，按像素找它，不依赖 OCR 认字
    implementation("org.opencv:opencv:4.10.0")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    // 底部导航和按钮上的图标。core 是基础那套，只有几十 KB
    implementation("androidx.compose.material:material-icons-core")

    // ===== Miuix（小米 HyperOS 风格组件库）=====
    // 整个界面的观感都靠它：分组卡片、右侧箭头行、粗滑块、圆角开关、底部导航。
    implementation("top.yukonga.miuix.kmp:miuix-android:0.8.8")
    implementation("top.yukonga.miuix.kmp:miuix-icons-android:0.8.8")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // ===== Shizuku =====
    // api：编程接口；provider：必须一起加，否则无法在 App 里接收 Shizuku 的 binder
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // ===== 本地 OCR（ML Kit 中文文字识别）=====
    // text-recognition-chinese：认中文（也认英文数字）。模型随 APK 一起装，
    // 离线可用、不上传画面。体积约 20MB 左右，第一次构建要下载一会儿。
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}

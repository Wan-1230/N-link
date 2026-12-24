plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

// 本机签名配置（local.properties，不入库；缺失时回退 debug 签名便于开发构建）
import java.util.Properties

val signingProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.nikonlink.app"
    compileSdk = 35

    /**
     * FR-62：无损 JPEG 裁剪走的 NDK 构建（libjpeg-turbo 3.2.2 源码已入 `src/main/cpp/`）。
     * 只编 arm64-v8a 与 x86_64：前者是目标机型，后者给模拟器验证；armeabi-v7a 可选（PRD §五 FR-62），
     * 为省构建时间未加。
     */
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.nikonlink.app"
        minSdk = 29 // Android 10 - PRD requirement: BLE 5.0 full support
        targetSdk = 35
        versionCode = 41
        versionName = "3.5.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                // 纯 C 无 STL 依赖；与 libjpeg-turbo 官方 Android 构建一致
                arguments += listOf("-DANDROID_STL=none")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        create("release") {
            if (signingProps.containsKey("RELEASE_STORE_FILE")) {
                storeFile = rootProject.file(signingProps.getProperty("RELEASE_STORE_FILE"))
                storePassword = signingProps.getProperty("RELEASE_STORE_PASSWORD")
                keyAlias = signingProps.getProperty("RELEASE_KEY_ALIAS")
                keyPassword = signingProps.getProperty("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (signingProps.containsKey("RELEASE_STORE_FILE")) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    // Robolectric 需要读取 Android 资源；不开这一项，@Config(sdk=[35]) 的用例会在
    // 资源加载阶段失败。仅影响单元测试，不进 APK。
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")

    // Lifecycle
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.lifecycle.livedata.ktx)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.service)

    // Coroutines
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)

    // Hilt DI
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    // @HiltWorker 的绑定由 androidx.hilt 的处理器生成；缺它时 HiltWorkerFactory 无法解析 Worker，
    // WorkManager 会回退反射构造并抛 NoSuchMethodException（2026-12-05 模拟器实测）。
    ksp(libs.hilt.work.compiler)

    // Room Database
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Navigation
    implementation(libs.navigation.fragment.ktx)
    implementation(libs.navigation.ui.ktx)
    // 照片预览页左右滑动切换上一张/下一张
    implementation(libs.viewpager2)

    // WorkManager
    implementation(libs.work.runtime.ktx)
    implementation(libs.work.hilt)

    // Image Loading

    // EXIF metadata (预览页拍摄信息)
    implementation(libs.androidx.exifinterface)

    // JSON Serialization
    implementation("com.google.code.gson:gson:2.11.0")

    // Logging
    implementation(libs.timber)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.robolectric)
}



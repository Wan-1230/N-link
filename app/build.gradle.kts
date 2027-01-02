plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

// 本机签名配置（local.properties，不入库；缺失时回退 debug 签名便于开发构建）
import java.util.Properties
import com.android.build.gradle.api.ApkVariantOutput

val signingProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.nikonlink.app"
    compileSdk = 36

    /**
     * FR-62：无损 JPEG 裁剪走的 NDK 构建（libjpeg-turbo 3.2.2 源码已入 `src/main/cpp/`）。
     * 只编 arm64-v8a 与 x86_64：前者是目标机型，后者给模拟器验证；armeabi-v7a 可选（PRD §五 FR-62），
     * 为省构建时间未加。
     */
    ndkVersion = signingProps.getProperty("NDK_VERSION") ?: "27.0.12077973"

    defaultConfig {
        applicationId = "com.nikonlink.app"
        minSdk = 29 // Android 10 - PRD requirement: BLE 5.0 full support
        targetSdk = 35
        versionCode = 43
        versionName = "4.0.0"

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

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // mochi-compose 低延迟触感音效直接映射 APK 内字节
    androidResources {
        noCompress += listOf("wav")
    }

    // Robolectric 需要读取 Android 资源；不开这一项，@Config(sdk=[35]) 的用例会在
    // 资源加载阶段失败。仅影响单元测试，不进 APK。
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

// 所有 APK 都带版本号和构建类型，避免多个版本的安装包都叫 app-debug.apk。
// 例：N-Link-4.0.0-debug.apk、N-Link-4.0.0-release.apk。
@Suppress("DEPRECATION")
android.applicationVariants.all {
    val variant = this
    outputs.all {
        val output = this as? ApkVariantOutput
        if (output != null) {
            val version = variant.versionName.removeSuffix("-${variant.buildType.name}")
            output.outputFileName = "N-Link-$version-${variant.buildType.name}.apk"
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.animation:animation")
    implementation(libs.mochi.compose)
    implementation(libs.mochi.icons)
    implementation(libs.kotlinx.collections.immutable)
    implementation("androidx.activity:activity-compose:${libs.versions.activityKtx.get()}")
    implementation("androidx.navigation:navigation-compose:${libs.versions.navigation.get()}")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:${libs.versions.lifecycle.get()}")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:${libs.versions.lifecycle.get()}")
    implementation("io.coil-kt:coil-compose:2.7.0")

    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.activity.ktx)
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
    ksp(libs.kotlin.metadata.jvm)
    ksp(libs.hilt.compiler)
    // @HiltWorker 的绑定由 androidx.hilt 的处理器生成；缺它时 HiltWorkerFactory 无法解析 Worker，
    // WorkManager 会回退反射构造并抛 NoSuchMethodException（2026-12-05 模拟器实测）。
    ksp(libs.hilt.work.compiler)

    // Room Database
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // WorkManager
    implementation(libs.work.runtime.ktx)
    implementation(libs.work.hilt)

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

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}



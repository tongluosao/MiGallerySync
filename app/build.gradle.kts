import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

// M2 抓包探针（TLS/DNS hook）只在调查时编译：./gradlew :app:assembleDebug -PmgsHookProbes=ON
val mgsHookProbes = (project.findProperty("mgsHookProbes") as String?) ?: "OFF"

android {
    namespace = "com.tongluosao.gallerysync"
    // libxposed api/service 102.0.0 的 AAR 元数据要求 compileSdk >= 37
    compileSdk = 37

    // 原生层：libxposed API 102 的 native_init.list 由框架在进程创建时直接 dlopen，
    // 不经过 ART，因此 HyperOS 4 的无 Java 相册进程也能装上 Hook。
    ndkVersion = "30.0.14904198"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
    }

    defaultConfig {
        applicationId = "com.tongluosao.gallerysync"
        minSdk = 28
        targetSdk = 36
        testInstrumentationRunner = "com.tongluosao.gallerysync.core.QualityValidationInstrumentation"
        // 发布必须升 versionCode：框架按目标进程里的 loadedVersionCode 判断那一代代码旧不旧。
        // 注意它不是"热重载失败"的原因（那是 onPackageReady 里的 detach()），号涨了也照样会被跳过
        versionCode = 178
        versionName = "1.3.3-rc1"

        ndk {
            // 只发 arm64：HyperOS 相册当前只有 arm64-v8a，且原生 Hook 与架构绑定
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20", "-fvisibility=hidden")
                arguments += "-DMGS_ENABLE_HOOK_PROBES=$mgsHookProbes"
            }
        }
    }

    packaging {
        jniLibs {
            // 不压缩直接映射：框架从 APK 直接 dlopen，解压会改变路径与加载方式
            useLegacyPackaging = false
        }
    }

    // 发布签名：CI 通过环境变量提供 keystore；本地没有这些变量时 release 不签名，
    // 仍可用 assembleDebug 装机验证。变量名见 .github/workflows/release.yml。
    val releaseKeystore = System.getenv("MGS_KEYSTORE_FILE")
    signingConfigs {
        if (!releaseKeystore.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("MGS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("MGS_KEY_ALIAS")
                keyPassword = System.getenv("MGS_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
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
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    // Hook 侧依赖：由 LSPosed 框架在运行时提供，只参与编译，不能打进 APK
    compileOnly(libs.libxposed.api)
    // 模块 App 侧依赖：与框架通信，用于 RemotePreferences 配置下发
    implementation(libs.libxposed.service)

    // 配置界面：Miuix 的 androidx.compose 版本由它的 POM 决定，不在此另钉一套
    implementation(libs.androidx.activity.compose)
    // HeifWriter uses a bitmap/surface path and HEVC tiled fallback on devices without a
    // flexible-YUV HEIC image encoder. ExifInterface reads source and output HEIF metadata.
    implementation(libs.androidx.heifwriter)
    implementation(libs.androidx.exifinterface)
    implementation(libs.miuix.ui)
    implementation(libs.miuix.preference)
    // 底栏图标（设置/进度）。不加也能编译，只是 MiuixIcons.Settings 这类扩展属性不存在
    implementation(libs.miuix.icons)
}







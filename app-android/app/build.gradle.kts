import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ---- 模块信息：读 ../module/module.prop（CI 会先换成本次构建打包进 APK 的模块的 module.prop） ----
val moduleProp = Properties().apply { rootProject.file("../module/module.prop").inputStream().use { load(it) } }
val moduleId: String = moduleProp.getProperty("id").trim()
val moduleVersion: String = moduleProp.getProperty("version").trim()
val moduleVersionCode: Int = moduleProp.getProperty("versionCode").trim().toInt()
// CI 构建号（GitHub Actions run_number）；本地编译为 0。App 内「检查更新」按它比较新旧
val buildNum: Int = System.getenv("GANDER_BUILD")?.toIntOrNull() ?: 0
// 更新来源仓库（发布 gander-b<构建号> release 的仓库）
val updateRepo: String = System.getenv("GITHUB_REPOSITORY") ?: "qaz69s/honk-tun"

android {
    namespace = "dev.gander.app"
    // material3 1.5（Compose BOM 2026.12.00）需要 compileSdk 37.1
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        // 包名 dev.gander.app（旧的 dev.honktun.gander / Honk Box 可以卸载）
        applicationId = "dev.gander.app"
        minSdk = 31
        targetSdk = 35
        // CI：3000000 + 构建号，每次推送都比上一版新
        versionCode = if (buildNum > 0) 3_000_000 + buildNum else 1
        versionName = if (buildNum > 0) "b$buildNum" else "dev"
        buildConfigField("int", "BUILD_NUM", "$buildNum")
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
        buildConfigField("String", "MODULE_ID", "\"$moduleId\"")
        buildConfigField("int", "MODULE_VERSION_CODE", "$moduleVersionCode")
        buildConfigField("String", "MODULE_VERSION", "\"$moduleVersion\"")
        // 纯 Kotlin App；只保留 androidx 小 native 库的 arm64 版本
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // 有自己的签名就用（GANDER_KEYSTORE 等环境变量，CI 里来自仓库 Secrets）；没有就用 debug 签名
    val ksPath = System.getenv("GANDER_KEYSTORE")
    val releaseKs = ksPath?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        create("release") {
            if (releaseKs != null) {
                storeFile = releaseKs
                storePassword = System.getenv("GANDER_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("GANDER_KEY_ALIAS")
                keyPassword = System.getenv("GANDER_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (releaseKs != null) "release" else "debug")
        }
    }

    // assets/module.zip（CI 放进来的内置模块）本身已压缩：原样存储
    androidResources {
        noCompress += listOf("zip")
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("com.caverock:androidsvg-aar:1.4")   // SVG 解码：策略组 SVG 图标 + 出口国旗
    // 配置订阅的后台定时拉取
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    // 覆写 / 配置应用 / 诊断脱敏 单元测试（JVM）
    testImplementation("junit:junit:4.13.2")
}

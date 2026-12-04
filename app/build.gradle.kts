import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

// Release 签名从 keystore.properties 读（该文件与 .jks 都不进仓库）。
// 换机器没带密钥时退回 debug 签名，保证 assembleRelease 仍然能出包。
val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.reader(Charsets.UTF_8).use { load(it) }
}
val releaseStore = keystoreProps.getProperty("storeFile")?.let { file(it) }
val hasReleaseKey = releaseStore?.exists() == true

android {
    namespace = "app.morelife"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "app.morelife"
        minSdk = 30
        targetSdk = 37
        versionCode = 34
        versionName = "1.1.20"
        // ML Kit 自带模型会把每个 ABI 都打进去；侧载只给手机用，arm64 一份就够
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            if (hasReleaseKey) {
                storeFile = releaseStore
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity)

    // 扫码：CameraX 预览 + ML Kit 条码识别（bundled 模型，离线可用）
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mlkit.barcode)

    testImplementation(libs.junit)
}

plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.hk256.unfoldbattery"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "dev.hk256.unfoldbattery"
        minSdk = 35
        targetSdk = 37
        versionCode = 2
        versionName = "0.1.1"
    }

    buildTypes {
        release {
            // 入口类由 src/main/keepRules 中的规则保护
            optimization {
                enable = true
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    // 本模块没有 Activity、没有界面，源码也未引用任何 androidx API；
    // 保留 appcompat/material 只会把整套组件库和资源表打进 APK
    compileOnly(libs.libxposed.api)
}
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "app.roze.timetablephotos"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "app.roze.timetablephotos"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.7.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    // フレームワークのみ使用 (外部依存なし)
}

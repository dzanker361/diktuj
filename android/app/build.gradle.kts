plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "cz.dl.diktuj"
    compileSdk = 35

    defaultConfig {
        applicationId = "cz.dl.diktuj"
        minSdk = 29
        targetSdk = 34
        versionCode = 3
        versionName = "2.1"
    }

    // Pevný podpisový klíč, aby šla appka aktualizovat přes sebe (každé sestavení má stejný podpis).
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

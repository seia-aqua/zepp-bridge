import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Health Connect library version. If the build cannot find it, pass for example -PhcVersion=1.1.0-alpha12.
val hcVersion = providers.gradleProperty("hcVersion").getOrElse("1.1.0")
val sdk = providers.gradleProperty("compileSdkVersion").getOrElse("36").toInt()

android {
    namespace = "zeppbridge.app"
    compileSdk = sdk

    defaultConfig {
        applicationId = "zeppbridge.app"
        minSdk = 28
        targetSdk = 35
        versionCode = 18
        versionName = "0.7.0"
    }

    // A fixed debug key, so a newer APK installs over the old one and keeps the sign-in and settings.
    // It only signs this personal debug build; it protects nothing.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.health.connect:connect-client:$hcVersion")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}

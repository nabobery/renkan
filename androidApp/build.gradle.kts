plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "app.renkan.android"
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = "app.renkan"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("boolean", "LOOPBACK_REPOSITORIES", "false")
    }

    buildTypes {
        // Installs beside the app and accepts extension repositories served over plain HTTP from
        // the device itself, to replay fixtures. No other build accepts plain HTTP.
        create("fixture") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".fixture"
            buildConfigField("boolean", "LOOPBACK_REPOSITORIES", "true")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
}

dependencies {
    androidTestImplementation(libs.androidx.test.runner)
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlin.junit)
}

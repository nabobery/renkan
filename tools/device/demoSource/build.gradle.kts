plugins {
    alias(libs.plugins.android.application)
}

val key = layout.buildDirectory.file("demo.keystore")
val certificate = layout.buildDirectory.file("demo.der")
val generateKey = tasks.register<Exec>("generateKey") {
    val keystore = key.get().asFile
    onlyIf { !keystore.exists() }
    outputs.file(key)
    commandLine(
        "keytool", "-genkeypair", "-keystore", keystore, "-storepass", "android", "-keypass", "android",
        "-alias", "demo", "-keyalg", "RSA", "-validity", "3650", "-dname", "CN=Renkan offline fixture",
    )
}
val exportCertificate = tasks.register<Exec>("exportCertificate") {
    dependsOn(generateKey)
    inputs.file(key)
    outputs.file(certificate)
    commandLine(
        "keytool", "-exportcert", "-keystore", key.get().asFile, "-storepass", "android",
        "-alias", "demo", "-file", certificate.get().asFile,
    )
}
tasks.matching { it.name.startsWith("validateSigning") }.configureEach { dependsOn(exportCertificate) }

android {
    namespace = "app.renkan.fixture.offline"
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }
    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 1
        versionName = "1.6.1"
    }
    signingConfigs.getByName("debug") {
        storeFile = key.get().asFile
        keyAlias = "demo"
        enableV2Signing = true
    }
    buildTypes.getByName("release") {
        signingConfig = signingConfigs.getByName("debug")
        isMinifyEnabled = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

configurations.matching { it.name.endsWith("RuntimeClasspath") }.configureEach {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
}

dependencies {
    compileOnly(project(":shared"))
    compileOnly(libs.okhttp)
}

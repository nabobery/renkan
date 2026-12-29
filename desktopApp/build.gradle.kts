import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.compose.ui)
    implementation(libs.kotlinx.coroutines.core)
}

compose.desktop {
    application {
        mainClass = "app.renkan.desktop.MainKt"
        jvmArgs += listOf("-Dapple.awt.application.appearance=system", "-Xmx1g")

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi)
            packageName = "Renkan"
            packageVersion = providers.gradleProperty("renkan.packageVersion").getOrElse("1.0.0")
            macOS {
                bundleID = "app.renkan"
            }
        }
    }
}

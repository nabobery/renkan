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
            vendor = "Renkan"
            macOS {
                bundleID = "app.renkan"
            }
            windows {
                // Never change it: Windows Installer does not treat an MSI with another upgrade code as an upgrade of earlier releases. See ADR 0045.
                upgradeUuid = "fb1caa8e-ab62-42f6-a692-9d3bc74ad691"
                // Per user, so installing needs no administrator. Windows Installer cannot upgrade a per-user install
                // to a per-machine one or back, so this stays as released. See ADR 0045.
                perUserInstall = true
                // %LOCALAPPDATA%\RenkanApp, one level deep, because a per-user jpackage MSI cleans up only the folders inside the
                // app, and Windows Installer validation (ICE64) rejects any other folder it creates in the user profile. Never the
                // library's %LOCALAPPDATA%\Renkan: uninstalling deletes everything in the install folder.
                installationPath = "RenkanApp"
                // No folder choice, so the installer never offers a folder this user cannot write to.
                dirChooser = false
                menu = true
                menuGroup = "Renkan"
            }
        }
    }
}

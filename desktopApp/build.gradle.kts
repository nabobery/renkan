import java.nio.file.Files
import java.nio.file.LinkOption
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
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

// Without a signing identity, Compose ad-hoc signs the app image only on an Apple silicon host. On an Intel host it
// removes the signature and leaves the app unsigned, so repeat its signing steps there. See ADR 0045.
val composeAdHocSignsAppImage =
    !System.getProperty("os.name").startsWith("Mac") || System.getProperty("os.arch") == "aarch64"
if (!composeAdHocSignsAppImage) {
    tasks.withType<AbstractJPackageTask>().configureEach {
        if (targetFormat == TargetFormat.AppImage) {
            doLast {
                val task = this as AbstractJPackageTask
                fun adHocSign(target: File, entitlements: File?) {
                    val command = listOf("codesign", "-vvvv", "--sign", "-", "--options", "runtime", "--force") +
                        (entitlements?.let { listOf("--entitlements", it.absolutePath) } ?: emptyList()) +
                        target.absolutePath
                    val process = ProcessBuilder(command).redirectErrorStream(true).start()
                    val output = process.inputStream.bufferedReader().readText()
                    if (process.waitFor() != 0) {
                        throw GradleException("codesign could not ad-hoc sign $target:\n$output")
                    }
                    task.logger.info(output)
                }

                val app = task.destinationDir.get().asFile.resolve("${task.packageName.get()}.app")
                val runtime = app.resolve("Contents/runtime")
                val runtimeEntitlements = task.macRuntimeEntitlementsFile.orNull?.asFile
                runtime.walkTopDown()
                    .filter { file ->
                        Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                            (Files.isExecutable(file.toPath()) || file.name.endsWith(".dylib") || file.name.endsWith(".jnilib"))
                    }
                    .forEach { adHocSign(it, runtimeEntitlements) }
                adHocSign(runtime, runtimeEntitlements)
                adHocSign(app, task.macEntitlementsFile.orNull?.asFile)
            }
        }
    }
}

import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.android.lint)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    android {
        namespace = "app.renkan.shared"
        compileSdk {
            version = release(libs.versions.android.compileSdk.get().toInt()) {
                minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
            }
        }
        minSdk = libs.versions.android.minSdk.get().toInt()
        withHostTest {}
        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
        }
    }

    jvm {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_21
        }
    }

    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "Shared"
            isStatic = true
        }
    }

    applyDefaultHierarchyTemplate()

    sourceSets {
        // Tests that open the bundled SQLite library. The Android host test JVM cannot load its
        // Android native library, so these run on the desktop JVM and the iOS simulator.
        val jvmAndIosTest = create("jvmAndIosTest") {
            dependsOn(commonTest.get())
        }
        jvmTest.get().dependsOn(jvmAndIosTest)
        iosTest.get().dependsOn(jvmAndIosTest)

        // Local chapter indexing reads files through Java APIs on Android and the desktop JVM.
        val jvmAndAndroidMain = create("jvmAndAndroidMain") {
            dependsOn(commonMain.get())
            dependencies {
                implementation(libs.commons.compress)
            }
        }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        androidMain.get().dependsOn(jvmAndAndroidMain)
        val jvmAndAndroidTest = create("jvmAndAndroidTest") {
            dependsOn(commonTest.get())
        }
        jvmTest.get().dependsOn(jvmAndAndroidTest)
        getByName("androidHostTest").dependsOn(jvmAndAndroidTest)

        commonMain.dependencies {
            api(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.androidx.sqlite)
            implementation(libs.androidx.sqlite.bundled)
            implementation(libs.kotlinx.coroutines.core)
        }
        androidMain.dependencies {
            // Extensions are built against these and find them in the app.
            implementation(libs.okhttp)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
        jvmTest.dependencies {
            implementation(libs.compose.ui.test)
        }
    }
}

// A local copy of a published catalog index and its independently extracted source IDs, replayed
// by PinnedCatalogTest on the JVM and the Android host. The files are inputs, so changing them reruns the tests.
listOf("renkan.catalogIndex", "renkan.catalogSourceIds").forEach { property ->
    providers.gradleProperty(property).orNull?.let { path ->
        tasks.withType<Test>().configureEach {
            systemProperty(property, path)
            inputs.file(path).withPropertyName(property).withPathSensitivity(PathSensitivity.NONE)
        }
    }
}

providers.gradleProperty("renkan.iosSimulator").orNull?.let { simulator ->
    tasks.withType<KotlinNativeSimulatorTest>().configureEach {
        device = simulator
    }
}

import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.android.lint)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

val capacityNormalHeap = providers.gradleProperty("renkan.capacityNormalHeap").orNull?.toBooleanStrict() ?: false
val capacitySqlite = providers.gradleProperty("renkan.capacitySqlite").orNull?.toBooleanStrict() ?: false

extensions.configure<KotlinMultiplatformAndroidComponentsExtension> {
    onVariants { variant ->
        variant.deviceTests.values.forEach { test ->
            if (capacityNormalHeap) test.applicationId.set("app.renkan.shared.capacity")
            if (capacitySqlite) {
                val libs = layout.buildDirectory.dir("capacity/jniLibs").get().asFile
                check(libs.resolve("arm64-v8a/librenkan_cache.so").isFile) { "Run tools/capacity/build-cache.sh android first" }
                checkNotNull(test.sources.jniLibs).addStaticSourceDirectory(libs.absolutePath)
            }
            test.manifestPlaceholders.put("testLargeHeap", (!capacityNormalHeap).toString())
        }
    }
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
        androidResources {
            enable = true
        }
        withHostTest {}
        withDeviceTest {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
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

        // Local chapter indexing and source requests use Java APIs on Android and the desktop JVM.
        val jvmAndAndroidMain = create("jvmAndAndroidMain") {
            dependsOn(commonMain.get())
            dependencies {
                implementation(libs.commons.compress)
                implementation(libs.okhttp)
            }
        }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        androidMain.get().dependsOn(jvmAndAndroidMain)
        val jvmAndAndroidTest = create("jvmAndAndroidTest") {
            dependsOn(commonTest.get())
        }
        jvmTest.get().dependsOn(jvmAndAndroidTest)
        getByName("androidHostTest").dependsOn(jvmAndAndroidTest)

        // The restore and merge capacity harness, which the desktop JVM and a device both run. It goes in
        // by directory rather than by a source set that depends on one of these, so that neither inherits it.
        val capacityTest = "src/capacityTest/kotlin"
        jvmTest.get().kotlin.srcDir(capacityTest)
        getByName("androidDeviceTest").kotlin.srcDir(capacityTest)

        commonMain.dependencies {
            api(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.androidx.sqlite)
            implementation(libs.androidx.sqlite.bundled)
            implementation(libs.kotlinx.coroutines.core)
        }
        jvmMain.dependencies {
            implementation(libs.jna)
        }
        androidMain.dependencies {
            implementation(libs.androidx.annotation)
            implementation(libs.androidx.webkit)
            // Extensions find these libraries and OkHttp from jvmAndAndroidMain in the app.
            implementation(libs.jsoup)
            implementation(libs.okhttp.brotli)
            implementation(libs.okhttp.zstd)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.serialization.json.okio)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
        getByName("androidDeviceTest").dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.androidx.test.runner)
            implementation(libs.jsoup)
            implementation(libs.okhttp)
        }
        jvmTest.dependencies {
            implementation(libs.compose.ui.test)
        }
    }
}

// The configuration cache checks this count again on every build, so a cached configuration from a host
// with another number of processors is not reused.
abstract class ProcessorCount : ValueSource<Int, ValueSourceParameters.None> {
    override fun obtain(): Int = Runtime.getRuntime().availableProcessors()
}

// Test classes run in up to this many JVMs at once, one per processor unless -Prenkan.testForks says otherwise.
// Gradle's --max-workers caps it too. Each fork keeps Gradle's default test heap.
val testForks = providers.gradleProperty("renkan.testForks")
    .map { value ->
        val forks = value.toIntOrNull()
        require(forks != null && forks >= 1) { "renkan.testForks must be a whole number of at least 1, not '$value'" }
        forks
    }
    .orElse(providers.of(ProcessorCount::class) {})
tasks.withType<Test>().configureEach {
    maxParallelForks = testForks.get()
}

// One shard of jvmTest: -Prenkan.jvmTestOnly=<file> runs only the classes the file lists, and
// -Prenkan.jvmTestExcept=<file> every other class. The file names one class per line, relative to the root.
val jvmTestShard = listOf("renkan.jvmTestOnly", "renkan.jvmTestExcept")
    .mapNotNull { property -> providers.gradleProperty(property).orNull?.let { property to it } }
if (jvmTestShard.isNotEmpty()) {
    require(jvmTestShard.size == 1) { "Pass renkan.jvmTestOnly or renkan.jvmTestExcept, not both" }
    val (property, path) = jvmTestShard.single()
    val classes = providers.fileContents(rootProject.layout.projectDirectory.file(path)).asText.get().lines()
        .map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }
    require(classes.isNotEmpty()) { "$path names no test classes" }
    tasks.named<Test>("jvmTest") {
        filter {
            classes.forEach { if (property == "renkan.jvmTestOnly") includeTestsMatching(it) else excludeTestsMatching(it) }
        }
    }
}

// A local copy of a published catalog index and its independently extracted source IDs, replayed
// by PinnedCatalogTest on the JVM and the Android host. The files are inputs, so changing them reruns the tests.
listOf("renkan.catalogIndex", "renkan.catalogSourceIds").forEach { property ->
    providers.gradleProperty(property).orNull?.let { path ->
        tasks.withType<Test>().configureEach {
            systemProperty(property, path)
            // Let PinnedCatalog name a missing input without Gradle printing its path.
            if (file(path).isFile) inputs.file(path).withPropertyName(property).withPathSensitivity(PathSensitivity.NONE)
        }
    }
}

typealias HostJar = java.util.zip.ZipFile

class ExtensionLibraryArguments(@get:Input val libraries: Provider<String>) : CommandLineArgumentProvider {
    override fun asArguments() = listOf("-Drenkan.extensionLibraries=${libraries.get()}")
}

// Match the transformed JAR names on the host test classpath. A metadata-only AAR can
// produce an empty JAR with the same filename as the Android implementation.
val extensionLibraries = configurations.named("androidRuntimeClasspath")
    .flatMap { runtime ->
        runtime.incoming.artifactView {
            attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "android-classes-jar")
        }.artifacts.resolvedArtifacts
    }
    .map { artifacts ->
        artifacts.mapNotNull { artifact ->
            val module = artifact.id.componentIdentifier as? ModuleComponentIdentifier ?: return@mapNotNull null
            val suppliesClasses = HostJar(artifact.file).use { jar ->
                jar.entries().asSequence().any { it.name.endsWith(".class") }
            }
            if (suppliesClasses) "${artifact.file.name}=${module.module} ${module.version}" else null
        }.sorted().joinToString(";")
    }
tasks.withType<Test>().matching { it.name == "testAndroidHostTest" }.configureEach {
    jvmArgumentProviders.add(ExtensionLibraryArguments(extensionLibraries))
}

class UpgradeFixtureArguments(@get:Input @get:Optional val path: Provider<String>) : CommandLineArgumentProvider {
    override fun asArguments() =
        listOf(path.orNull ?: throw GradleException("Pass -Prenkan.upgradeFixture=<path> to name the library file to write."))
}

// The frozen version 23 library of LibraryMigrationTest as a file, which the Windows workflow installs Renkan over.
tasks.register<JavaExec>("writeLibraryUpgradeFixture") {
    description = "Writes the frozen version 23 library to the new file -Prenkan.upgradeFixture names."
    val test = kotlin.jvm().compilations.getByName("test")
    classpath(test.output.allOutputs, test.runtimeDependencyFiles)
    mainClass = "app.renkan.library.storage.LibraryUpgradeFixtureKt"
    argumentProviders.add(UpgradeFixtureArguments(providers.gradleProperty("renkan.upgradeFixture")))
}

providers.gradleProperty("renkan.extensionJars").orNull?.let { path ->
    tasks.withType<Test>().matching { it.name == "testAndroidHostTest" }.configureEach {
        systemProperty("renkan.extensionJars", path)
        // Let the test name a missing input without Gradle printing its path.
        if (file(path).isDirectory) inputs.dir(path).withPropertyName("renkan.extensionJars").withPathSensitivity(PathSensitivity.NONE)
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}

// Local copies of backups and the list naming them, replayed by PinnedBackupsTest. Each property is
// passed on by itself, so the test can refuse one without the other.
val backupReplay = listOf("renkan.backupDirectory", "renkan.backupList", "renkan.aidokuBackupList")
    .mapNotNull { property -> providers.gradleProperty(property).orNull?.let { property to it } }
if (backupReplay.isNotEmpty()) {
    tasks.withType<Test>().configureEach {
        backupReplay.forEach { (property, path) -> systemProperty(property, path) }
        // The files are read by path and checked by the test, so an earlier result never stands in for a replay.
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}

// Capacity runs measure a restore or a merge on a generated library, so they happen only when asked for and
// never stand in for an earlier measurement. One JVM at a time keeps other test classes off the measured run.
providers.gradleProperty("renkan.capacity").orNull?.let { capacity ->
    tasks.withType<Test>().configureEach {
        maxParallelForks = 1
        systemProperty("renkan.capacity", capacity)
        listOf("renkan.capacityRuns", "renkan.capacityHeaps", "renkan.capacityOut", "renkan.capacityMergeAllowanceMiB", "renkan.capacityEncrypted")
            .forEach { property ->
                providers.gradleProperty(property).orNull?.let { value -> systemProperty(property, value) }
            }
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}

// The real keychain tests make and delete a keychain file of their own, so they run only when asked for and never
// stand in for an earlier run.
providers.gradleProperty("renkan.realKeychain").orNull?.let { realKeychain ->
    tasks.withType<Test>().matching { it.name == "jvmTest" }.configureEach {
        systemProperty("renkan.realKeychain", realKeychain)
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}

// The macOS guest tests boot the owner and guest that macHost/vm/run.py signs and stages, on trusted synthetic code
// only, so they run only when asked for and never stand in for an earlier run.
providers.gradleProperty("renkan.macGuest").orNull?.let { build ->
    tasks.withType<Test>().matching { it.name == "jvmTest" }.configureEach {
        systemProperty("renkan.macGuest", build)
        providers.gradleProperty("renkan.macGuestOut").orNull?.let { systemProperty("renkan.macGuestOut", it) }
        providers.gradleProperty("renkan.macGuestRun").orNull?.let { systemProperty("renkan.macGuestRun", it) }
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}

// Measurements run in one JVM so other test classes stay off the measured run.
if (providers.environmentVariable("RENKAN_CAPACITY_SQLITE").isPresent ||
    providers.environmentVariable("RENKAN_EXPORT_CHAPTERS").isPresent ||
    providers.environmentVariable("RENKAN_EXPORT_SAMPLES").orNull == "1"
) {
    tasks.withType<Test>().matching { it.name == "jvmTest" }.configureEach {
        maxParallelForks = 1
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}

// An Aidoku export measurement runs with the desktop app's heap.
if (providers.environmentVariable("RENKAN_AIDOKU_EXPORT_CHAPTERS").isPresent) {
    tasks.withType<Test>().matching { it.name == "jvmTest" }.configureEach {
        maxHeapSize = "1g"
        maxParallelForks = 1
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}

providers.gradleProperty("renkan.iosSimulator").orNull?.let { simulator ->
    tasks.withType<KotlinNativeSimulatorTest>().configureEach {
        device = simulator
    }
}

// Compose resources gives this task no output directory, which fails it. The device tests have no resources.
tasks.matching { it.name == "copyAndroidDeviceTestComposeResourcesToAndroidAssets" }.configureEach { enabled = false }

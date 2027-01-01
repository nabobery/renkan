package app.renkan.capacity

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * Runs one capacity scenario on this device, one to a process, and writes what it measured. It does nothing
 * unless `renkan.capacity` names the scenario. See tools/capacity/README.md for the two heap modes.
 *
 * A normal-heap batch holds [ForegroundActivity] on top with the screen on for the whole run, so that it is
 * scheduled as the app the person is using. `renkan.capacityForeground false` leaves it out, for a control run.
 */
class CapacityDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val context = instrumentation.targetContext

    @Test
    fun measuresTheScenarioThatWasAskedFor() {
        val entry = arguments.getString(ARG_ENTRY) ?: return
        val parts = entry.split(':')
        val scenario = Scenario.entries.first { it.name.equals(parts[0], ignoreCase = true) }
        val shape = Shape.entries.first { it.name.equals(parts[1], ignoreCase = true) }
        val chapters = parts[2].toInt()
        val batch = arguments.getString(ARG_BATCH)
        val regularMiB = context.getSystemService(ActivityManager::class.java).memoryClass.toLong()
        val heapMiB = if (context.packageName == "app.renkan.shared.capacity") {
            require(!batch.isNullOrBlank()) { "Name this run's batch with renkan.capacityBatch" }
            require(!arguments.containsKey(ARG_HEAP)) { "The normal-heap APK takes no heap override" }
            check(context.applicationInfo.flags and ApplicationInfo.FLAG_LARGE_HEAP == 0)
            val maximum = Runtime.getRuntime().maxMemory()
            check(maximum == regularMiB * MIB_BYTES) {
                "Runtime maximum $maximum bytes differs from the regular memory class of $regularMiB MiB"
            }
            regularMiB
        } else {
            require(batch == null) { "A capacity batch needs the normal-heap APK" }
            arguments.getString(ARG_HEAP)?.toLong() ?: regularMiB
        }
        val run = arguments.getString(ARG_RUN)?.toInt() ?: 1
        val seed = arguments.getString(ARG_SEED)?.toLong() ?: SEED
        val keep = arguments.getString(ARG_KEEP).toBoolean()
        val foreground = batch != null && arguments.getString(ARG_FOREGROUND)?.toBooleanStrict() != false
        val root = File(context.noBackupFilesDir, WORK).apply { mkdirs() }
        val work = File(root, RUN)
        // A cold open reads the library that an earlier restore kept, which outlives this run's own directory.
        val database = arguments.getString(ARG_COLD_FROM)?.let { File(context.noBackupFilesDir, it) }
            ?: File(if (keep) File(root, KEPT) else root, DATABASE).apply { parentFile?.mkdirs() }
        val config = CapacityConfig(
            scenario = scenario,
            shape = shape,
            chapters = chapters,
            seed = seed,
            run = run,
            heapClassMiB = heapMiB,
            productionAvailableBytes = productionAvailableBytes(heapMiB),
            databasePath = database.toPath(),
            workDir = work.toPath(),
            sqliteExtension = if (arguments.getString(ARG_SQLITE)?.toBooleanStrict() == true) "librenkan_cache.so" else null,
            capChapters = if (scenario == Scenario.OverCap) CAPACITY_CHAPTER_CAP else null,
        )
        val screen = if (foreground) holdForeground() else null
        val started = scheduling()
        var ended: JSONObject? = null
        var stayedOnTop = false
        val result = try {
            runBlocking {
                runCapacity(
                    config,
                    AndroidProbe(),
                    FileDocuments(),
                    localChapters = { folder -> FileDocuments.describe(folder.toFile()) },
                )
            }
        } finally {
            ended = scheduling()
            if (screen != null) {
                instrumentation.runOnMainSync {
                    stayedOnTop = screen.pauses == 0 &&
                        ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(screen) == Stage.RESUMED
                    screen.finish()
                }
            }
            work.deleteRecursively()
            if (!keep) root.deleteRecursively()
        }
        val line = result.toJsonLine()
        val path = if (batch == null) write(line) else {
            val device = JSONObject().put("model", Build.MODEL).put("api", Build.VERSION.SDK_INT).put("batch", batch)
                .put("foreground", foreground)
            val held = JSONObject().put("started", started).put("ended", ended)
            if (foreground) held.put("stayedOnTop", stayedOnTop)
            write(JSONObject(line).put("normalHeap", device).put("scheduling", held).toString())
        }
        Log.i(TAG, "the result of $entry run $run at $heapMiB MiB is at ${path.absolutePath}")
        instrumentation.sendStatus(STATUS_RESULT, Bundle().apply { putString(STATUS_PATH, path.absolutePath) })
        assertTrue(result.passed, "${result.scenario} did not pass: ${result.reason}; checks ${result.checks}")
        if (foreground) assertTrue(stayedOnTop, "ForegroundActivity left the resumed state during the run")
    }

    /** Starts [ForegroundActivity] and returns it once it is resumed, with the screen on and the phone unlocked. */
    private fun holdForeground(): ForegroundActivity {
        check(context.getSystemService(PowerManager::class.java).isInteractive) { "A foreground run needs the screen on" }
        check(!context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            "A foreground run needs the phone unlocked"
        }
        val intent = Intent(context, ForegroundActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val screen = instrumentation.startActivitySync(intent) as ForegroundActivity
        instrumentation.waitForIdleSync()
        var stage: Stage? = null
        instrumentation.runOnMainSync { stage = ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(screen) }
        check(stage == Stage.RESUMED) { "ForegroundActivity is $stage, not resumed" }
        return screen
    }

    /** How the system schedules this process now: its cgroups, OOM adjustment, importance and the screen. */
    private fun scheduling(): JSONObject {
        val state = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }
        return JSONObject()
            .put("cgroup", File("/proc/self/cgroup").readText().trim())
            .put("oomScoreAdj", File("/proc/self/oom_score_adj").readText().trim().toInt())
            .put("importance", state.importance)
            .put("interactive", context.getSystemService(PowerManager::class.java).isInteractive)
            .put("keyguardLocked", context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
    }

    /** Writes [line] where the host can pull it, and returns the file it went to. */
    private fun write(line: String): File {
        val directory = context.getExternalFilesDir(null) ?: context.noBackupFilesDir
        val file = File(directory, RESULT).apply { parentFile?.mkdirs() }
        file.appendText(line + "\n")
        Log.i(TAG, line)
        return file
    }

    private companion object {
        const val TAG = "RenkanCapacity"
        const val RESULT = "capacity-result.jsonl"
        const val WORK = "capacity"
        const val RUN = "run"
        const val KEPT = "kept"
        const val DATABASE = "library.db"
        const val STATUS_RESULT = 2
        const val STATUS_PATH = "capacityResult"

        const val ARG_ENTRY = "renkan.capacity"
        const val ARG_SQLITE = "renkan.capacitySqlite"
        const val ARG_BATCH = "renkan.capacityBatch"
        const val ARG_RUN = "renkan.capacityRun"
        const val ARG_HEAP = "renkan.capacityHeap"
        const val ARG_SEED = "renkan.capacitySeed"
        const val ARG_COLD_FROM = "renkan.capacityColdFrom"
        const val ARG_KEEP = "renkan.capacityKeep"
        const val ARG_FOREGROUND = "renkan.capacityForeground"

        /** The same seed for every run, so that two runs differ only in their heap and their repetition. */
        const val SEED = 20_240_101L
    }
}

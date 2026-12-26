"""Checks the device, environment and Gradle helpers against fake tools, without a JDK, device or Gradle."""

import gzip
import hashlib
import http.client
import os
from pathlib import Path
import select
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest

HERE = Path(__file__).resolve().parent
TOOLS = HERE.parent
REPO = TOOLS.parent


def write_exe(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    path.chmod(0o755)
    return path


def stop(process):
    process.kill()
    process.wait()


def fake_jdk(home, version):
    write_exe(home / "bin" / "java", f"""#!/bin/sh
echo 'openjdk version "{version}" 2026-01-01' >&2
""")
    return home


class Sandbox:
    """A temporary home and repository copy holding the helpers, with fake tools on PATH."""

    def __init__(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.home = self.root / "home"
        self.home.mkdir()
        self.repo = self.root / "repo"
        (self.repo / "tools" / "device").mkdir(parents=True)
        for name in ("gradle.sh",):
            shutil.copy2(TOOLS / name, self.repo / "tools" / name)
        for name in ("env.sh", "emu.sh", "ui.py"):
            shutil.copy2(HERE / name, self.repo / "tools" / "device" / name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.out = self.root / "out"
        self.out.mkdir()
        self.env = {
            "HOME": str(self.home),
            "PATH": f"{self.bin}:/usr/bin:/bin",
            "OUT": str(self.out),
            "RENKAN_JAVA_HOME_COMMAND": "/usr/bin/false",
        }

    def close(self):
        self.tmp.cleanup()

    def gradle_jdk(self, version="21.0.13"):
        return fake_jdk(self.home / ".gradle" / "jdks" / "eclipse_adoptium-21-aarch64-os_x.2" / "jdk-21+2" / "Contents" / "Home", version)

    def lock_that_runs(self, before=""):
        """A stand-in for agent-heavy that runs `before`, then the command after `--` as the holder."""
        write_exe(self.bin / "agent-heavy", f"""#!/bin/sh
printf '%s\\n' "$@" > "$OUT/heavy-args"
{before}
while [ "$1" != -- ]; do shift; done
shift
AGENT_HEAVY_HELD=1 AGENT_HEAVY_RESOURCES=android-device exec "$@"
""")

    def gradlew(self, body):
        write_exe(self.repo / "gradlew", "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$OUT/gradle-args\"\n" + body)

    def run(self, args, timeout=60, **env):
        merged = dict(self.env, **env)
        return subprocess.run(args, cwd=self.repo, env=merged, capture_output=True, text=True,
                              timeout=timeout, stdin=subprocess.DEVNULL)


class EnvTest(unittest.TestCase):
    def setUp(self):
        self.box = Sandbox()
        self.addCleanup(self.box.close)

    def java_home_after_sourcing(self, **env):
        return self.box.run(["/bin/sh", "-c", '. tools/device/env.sh && printf "%s\\n" "$JAVA_HOME"'], **env)

    def test_rejects_a_homebrew_jdk_and_finds_the_gradle_jdk_21(self):
        found = self.box.gradle_jdk()
        result = self.java_home_after_sourcing(JAVA_HOME="/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), str(found))

    def test_rejects_a_jdk_that_is_not_21(self):
        other = fake_jdk(self.box.root / "jdk25", "25.0.1")
        found = self.box.gradle_jdk()
        result = self.java_home_after_sourcing(JAVA_HOME=str(other))
        self.assertEqual(result.stdout.strip(), str(found))

    def test_keeps_an_inherited_jdk_21(self):
        mine = fake_jdk(self.box.root / "temurin-21", "21.0.2")
        self.box.gradle_jdk()
        result = self.java_home_after_sourcing(JAVA_HOME=str(mine))
        self.assertEqual(result.stdout.strip(), str(mine))

    def test_fails_with_a_named_message_without_a_jdk_21(self):
        result = self.java_home_after_sourcing()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("No JDK 21", result.stderr)

    def test_keeps_the_callers_variables(self):
        self.box.gradle_jdk()
        names = ("jdk", "sdk", "top", "dir", "tool", "candidate", "rest", "entry")
        script = " ".join(f"{name}=mine;" for name in names) + " . tools/device/env.sh && echo " + \
            " ".join(f"${name}" for name in names)
        result = self.box.run(["/bin/sh", "-c", script])
        self.assertEqual(result.stdout.split(), ["mine"] * len(names), result.stderr)

    def test_moves_the_jdk_to_the_front_of_path(self):
        found = self.box.gradle_jdk()
        result = self.box.run(["/bin/sh", "-c", '. tools/device/env.sh && printf "%s\\n" "$PATH"'],
                              PATH=f"{self.box.bin}:/usr/bin:/bin:{found}/bin")
        self.assertEqual(result.stdout.strip().split(":")[0], f"{found}/bin")
        self.assertEqual(result.stdout.count(f"{found}/bin"), 1)

    def test_keeps_empty_path_entries_in_every_shell(self):
        found = self.box.gradle_jdk()
        shells = [shell for shell in ("/bin/sh", "/bin/dash", "/bin/bash", "/bin/zsh") if os.path.exists(shell)]
        for shell in shells:
            with self.subTest(shell=shell):
                result = self.box.run([shell, "-c", '. tools/device/env.sh && printf "%s\\n" "$PATH"'],
                                      PATH=f"{self.box.bin}::/usr/bin:/bin:")
                self.assertEqual(result.stdout.strip(), f"{found}/bin:{self.box.bin}::/usr/bin:/bin:", result.stderr)

    def test_accepts_a_jdk_21_that_prints_a_notice_first(self):
        mine = self.box.root / "temurin-21"
        write_exe(mine / "bin" / "java", """#!/bin/sh
echo 'Picked up JAVA_TOOL_OPTIONS: -Dfile.encoding=UTF-8' >&2
echo 'openjdk version "21.0.2" 2024-01-16' >&2
""")
        result = self.java_home_after_sourcing(JAVA_HOME=str(mine))
        self.assertEqual(result.stdout.strip(), str(mine), result.stderr)

    def test_leaves_the_callers_shell_options_alone(self):
        self.box.gradle_jdk()
        script = 'unset IFS; set -u -f; . tools/device/env.sh && case $- in *f*) echo still-noglob ;; esac'
        for shell in ("/bin/sh", "/bin/bash"):
            with self.subTest(shell=shell):
                result = self.box.run([shell, "-c", script])
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.strip(), "still-noglob")

    def test_sets_android_home_only_when_the_sdk_exists(self):
        self.box.gradle_jdk()
        script = '. tools/device/env.sh && printf "%s\\n" "${ANDROID_HOME:-unset}"'
        self.assertEqual(self.box.run(["/bin/sh", "-c", script]).stdout.strip(), "unset")
        sdk = self.box.home / "Library" / "Android" / "sdk"
        (sdk / "platform-tools").mkdir(parents=True)
        (self.box.home / "Android" / "Sdk" / "platform-tools").mkdir(parents=True)
        result = self.box.run(["/bin/sh", "-c", script + '; printf "%s\\n" "$PATH"'])
        lines = result.stdout.splitlines()
        self.assertIn(lines[0], {str(sdk), str(self.box.home / "Android" / "Sdk")})
        self.assertIn(f"{lines[0]}/platform-tools", lines[1])


class GradleTest(unittest.TestCase):
    def setUp(self):
        self.box = Sandbox()
        self.addCleanup(self.box.close)
        self.box.gradle_jdk()

    def args(self):
        return (self.box.out / "gradle-args").read_text().splitlines()

    def test_returns_gradles_failing_status_and_names_the_log(self):
        self.box.gradlew("echo '> Task :shared:jvmTest FAILED'\necho 'BUILD FAILED in 3s'\nexit 3\n")
        result = self.box.run(["tools/gradle.sh", ":shared:jvmTest"])
        self.assertEqual(result.returncode, 3, result.stdout + result.stderr)
        self.assertIn("> Task :shared:jvmTest FAILED", result.stdout)
        self.assertIn("BUILD FAILED", result.stdout)
        log = result.stdout.strip().splitlines()[-1].split("Full log: ")[-1]
        self.assertIn("build/gradle-logs/", log)
        self.assertTrue(Path(log).exists())

    def test_success_keeps_the_exit_status_a_tail_would_hide(self):
        self.box.gradlew("echo 'BUILD SUCCESSFUL in 1s'\n")
        self.assertEqual(self.box.run(["tools/gradle.sh", ":shared:jvmTest"]).returncode, 0)

    def test_adds_offline_max_workers_and_plain_console(self):
        self.box.gradlew("")
        self.box.run(["tools/gradle.sh", ":shared:jvmTest", "--tests", "app.renkan.A B"])
        args = self.args()
        self.assertIn("--offline", args)
        self.assertIn("--max-workers=2", args)
        self.assertIn("--console=plain", args)
        self.assertIn("app.renkan.A B", args)

    def test_online_and_caller_workers_are_respected(self):
        self.box.gradlew("")
        self.box.run(["tools/gradle.sh", "--online", "--", "--max-workers=4", "help"])
        args = self.args()
        self.assertNotIn("--offline", args)
        self.assertIn("--max-workers=4", args)
        self.assertNotIn("--max-workers=2", args)

    def test_takes_the_machine_lock_and_passes_its_busy_status_through(self):
        self.box.gradlew("echo ran > \"$OUT/ran\"\n")
        write_exe(self.box.bin / "agent-heavy", "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$OUT/heavy-args\"\nexit 75\n")
        result = self.box.run(["tools/gradle.sh", "help"])
        self.assertEqual(result.returncode, 75)
        self.assertIn("did not start", result.stdout + result.stderr)
        self.assertFalse((self.box.out / "ran").exists())
        self.assertIn("run", (self.box.out / "heavy-args").read_text().splitlines())

    def test_runs_directly_inside_a_held_lock(self):
        self.box.gradlew("echo ran > \"$OUT/ran\"\n")
        write_exe(self.box.bin / "agent-heavy", "#!/bin/sh\nexit 75\n")
        result = self.box.run(["tools/gradle.sh", "help"], AGENT_HEAVY_HELD="1")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue((self.box.out / "ran").exists())

    def test_fails_before_gradle_without_a_jdk_21(self):
        shutil.rmtree(self.box.home / ".gradle")
        self.box.gradlew("echo ran > \"$OUT/ran\"\n")
        result = self.box.run(["tools/gradle.sh", "help"])
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.box.out / "ran").exists())


UI_XML = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation="0">
<node text="Library" content-desc="" bounds="[0,0][100,50]" />
<node text="" content-desc="Open settings" bounds="[200,100][300,200]" />
<node text="" content-desc="" bounds="[0,0][1,1]" />
<node text="Reader" content-desc="Open reader" bounds="[0,300][100,400]" />
</hierarchy>"""


class UiTest(unittest.TestCase):
    def setUp(self):
        self.box = Sandbox()
        self.addCleanup(self.box.close)
        (self.box.root / "ui.xml").write_text(UI_XML)
        # The dump lands in a file standing in for the device's; it stays unwritten while dump-fails exists.
        write_exe(self.box.bin / "adb", f"""#!/bin/sh
echo "$@" >> "$OUT/adb-calls"
case "$*" in
  *devices*) printf 'List of devices attached\\n%b' "${{FAKE_DEVICES-emulator-5554\\tdevice\\n}}" ;;
  *get-state*) if [ -f "$OUT/gone" ]; then exit 1; fi; echo device ;;
  *"uiautomator dump"*)
    case "$*" in *"rm -f"*) rm -f "$OUT/device-dump.xml" ;; esac
    if [ -f "$OUT/dump-fails" ]; then echo 'ERROR: could not get idle state.'; exit 1; fi
    cp "{self.box.root}/ui.xml" "$OUT/device-dump.xml" ;;
  *"exec-out cat"*) cat "$OUT/device-dump.xml" 2>/dev/null || echo 'cat: No such file or directory' ;;
  *"input tap"*) ;;
  *) ;;
esac
""")

    def ui(self, *args, timeout=30):
        return self.box.run([sys.executable, "-I", "tools/device/ui.py", *args], timeout=timeout)

    def test_labels_lists_text_and_descriptions_with_centres(self):
        result = self.ui("labels")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Library", result.stdout)
        self.assertIn("Open settings", result.stdout)
        self.assertIn("250,150", result.stdout)

    def test_an_element_with_text_and_a_description_answers_to_both(self):
        self.assertEqual(self.ui("has", "Open reader").returncode, 0)
        self.assertEqual(self.ui("wait-for", "Open reader", "--timeout", "5").returncode, 0)
        labels = self.ui("labels").stdout
        self.assertIn("50,350\tReader", labels)
        self.assertIn("50,350\tOpen reader", labels)
        result = self.ui("tap", "reader")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("input tap 50 350", (self.box.out / "adb-calls").read_text())

    def test_a_failed_capture_does_not_reread_the_last_screen(self):
        self.assertEqual(self.ui("has", "Library").returncode, 0)
        (self.box.out / "dump-fails").write_text("")
        result = self.ui("has", "Library")
        self.assertEqual(result.returncode, 5, result.stderr)
        self.assertIn("Could not read the screen", result.stderr)

    def test_an_invalid_pattern_is_an_argument_error(self):
        for args in (("has", "["), ("tap", "("), ("wait-for", "["), ("wait-for", "x", "--fail-on", "[")):
            with self.subTest(args=args):
                result = self.ui(*args, "--timeout", "1") if args[0] == "wait-for" else self.ui(*args)
                self.assertEqual(result.returncode, 5, result.stderr)
                self.assertIn("not a valid regular expression", result.stderr)
                self.assertNotIn("Traceback", result.stderr)
        self.assertEqual(self.ui("tap", "10,20").returncode, 0)

    def test_wait_for_without_a_device_is_not_a_failure_label(self):
        result = self.box.run([sys.executable, "-I", "tools/device/ui.py", "wait-for", "Downloads", "--fail-on",
                               "x", "--timeout", "5"], FAKE_DEVICES="")
        self.assertEqual(result.returncode, 4, result.stderr)
        self.assertIn("No device is attached", result.stderr)

    def test_more_than_one_device_is_a_setup_error(self):
        result = self.box.run([sys.executable, "-I", "tools/device/ui.py", "has", "Library"],
                              FAKE_DEVICES="emulator-5554\tdevice\nemulator-5556\tdevice\n")
        self.assertEqual(result.returncode, 5, result.stderr)
        self.assertIn("More than one device", result.stderr)

    def test_wait_for_refuses_waits_that_cannot_end_or_go_backwards(self):
        for flag, value in (("--interval", "-1"), ("--timeout", "nan"), ("--timeout", "inf"), ("--timeout", "-2")):
            with self.subTest(flag=flag, value=value):
                result = self.ui("wait-for", "Downloads", flag, value, timeout=10)
                self.assertEqual(result.returncode, 5, result.stderr)
                self.assertIn("finite number of seconds", result.stderr)
                self.assertNotIn("Traceback", result.stderr)

    def test_tap_finds_one_label_and_taps_its_centre(self):
        self.assertEqual(self.ui("tap", "settings").returncode, 0)
        self.assertIn("input tap 250 150", (self.box.out / "adb-calls").read_text())

    def test_tap_refuses_a_missing_label(self):
        self.assertNotEqual(self.ui("tap", "Downloads").returncode, 0)

    def test_wait_for_returns_on_a_match(self):
        self.assertEqual(self.ui("wait-for", "Lib.*", "--timeout", "5").returncode, 0)

    def test_wait_for_stops_on_the_failure_pattern(self):
        result = self.ui("wait-for", "Downloads", "--fail-on", "Open sett", "--timeout", "20")
        self.assertEqual(result.returncode, 1)
        self.assertIn("Open settings", result.stdout + result.stderr)

    def test_wait_for_times_out(self):
        started = time.monotonic()
        result = self.ui("wait-for", "Downloads", "--timeout", "2", "--interval", "0.2")
        self.assertEqual(result.returncode, 2)
        self.assertLess(time.monotonic() - started, 10)

    def test_wait_for_stops_when_the_watched_process_dies(self):
        writer = subprocess.Popen(["sleep", "1"])
        started = time.monotonic()
        result = self.ui("wait-for", "Downloads", "--watch-pid", str(writer.pid), "--timeout", "30",
                         "--interval", "0.2")
        writer.wait()
        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertLess(time.monotonic() - started, 10)

    def test_finds_adb_in_the_default_sdk_without_android_home(self):
        sdk_adb = self.box.home / "Library" / "Android" / "sdk" / "platform-tools" / "adb"
        sdk_adb.parent.mkdir(parents=True)
        (self.box.bin / "adb").rename(sdk_adb)
        result = self.ui("labels")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Library", result.stdout)

    def test_names_the_missing_sdk_instead_of_a_traceback(self):
        (self.box.bin / "adb").unlink()
        result = self.ui("labels")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.returncode, 5)
        self.assertIn("No adb found", result.stderr)
        self.assertNotIn("Traceback", result.stderr)

    def test_wait_for_timeout_bounds_a_hanging_adb_call(self):
        write_exe(self.box.bin / "adb", """#!/bin/sh
case "$*" in
  *devices*) printf 'List of devices attached\\nemulator-5554\\tdevice\\n' ;;
  *get-state*) echo device ;;
  *) exec sleep 20 ;;
esac
""")
        started = time.monotonic()
        result = self.ui("wait-for", "Downloads", "--timeout", "2", "--interval", "0.2", timeout=40)
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assertLess(time.monotonic() - started, 6)

    def test_wait_for_timeout_covers_finding_the_device(self):
        write_exe(self.box.bin / "adb", """#!/bin/sh
case "$*" in
  *devices*) sleep 3; printf 'List of devices attached\\nemulator-5554\\tdevice\\n' ;;
  *get-state*) echo device ;;
esac
""")
        started = time.monotonic()
        result = self.ui("wait-for", "Downloads", "--timeout", "0.5", "--interval", "0.1")
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assertLess(time.monotonic() - started, 2.5)

    def test_wait_for_stops_when_the_device_goes_away(self):
        (self.box.out / "gone").write_text("")
        result = self.ui("wait-for", "Downloads", "--timeout", "30", "--interval", "0.2")
        self.assertEqual(result.returncode, 4)


class EmulatorTest(unittest.TestCase):
    def setUp(self):
        self.box = Sandbox()
        self.addCleanup(self.box.close)
        self.box.gradle_jdk()
        sdk = self.box.home / "Library" / "Android" / "sdk"
        self.adb = write_exe(sdk / "platform-tools" / "adb", """#!/bin/sh
case "$*" in
  *devices*) printf 'List of devices attached\\n%s' "${FAKE_DEVICES:-}" ;;
  *) ;;
esac
""")
        self.emulator = sdk / "emulator" / "emulator"
        self.state = self.box.repo / "build" / "device"
        self.addCleanup(self.stop_started_emulator)

    def stop_started_emulator(self):
        pid_file = self.state / "emulator.pid"
        if pid_file.exists():
            try:
                os.kill(int(pid_file.read_text().split()[0]), 9)
            except (ProcessLookupError, ValueError):
                pass

    def emulator_that_stays_up(self):
        write_exe(self.emulator, """#!/bin/sh
case "$1" in -list-avds) echo renkan_test; exit 0 ;; esac
printf '%s\\n' "$@" > "$OUT/emulator-args"
touch "$OUT/launched"
exec sleep 60
""")

    def test_up_checks_again_for_an_emulator_once_it_holds_the_lock(self):
        write_exe(self.emulator, """#!/bin/sh
case "$1" in -list-avds) echo renkan_test; exit 0 ;; esac
touch "$OUT/launched"
exit 1
""")
        write_exe(self.adb, """#!/bin/sh
case "$*" in
  *devices*) printf 'List of devices attached\\n'; [ ! -f "$OUT/locked" ] || printf 'emulator-5554\\tdevice\\n' ;;
esac
""")
        self.box.lock_that_runs(before='touch "$OUT/locked"')
        result = self.box.run(["tools/device/emu.sh", "up"])
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("already attached", result.stdout)
        self.assertIn("--resource\nandroid-device\n", (self.box.out / "heavy-args").read_text())
        self.assertFalse((self.box.out / "launched").exists())

    def test_boot_waits_for_the_emulator_it_launched(self):
        self.emulator_that_stays_up()
        write_exe(self.adb, """#!/bin/sh
case "$*" in
  *devices*) printf 'List of devices attached\\n'
    [ ! -f "$OUT/launched" ] || printf 'emulator-5590\\tdevice\\nemulator-5554\\tdevice\\n' ;;
  *getprop*) [ ! -f "$OUT/launched" ] || echo 1 ;;
esac
""")
        result = self.box.run(["tools/device/emu.sh", "up"])
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        args = (self.box.out / "emulator-args").read_text().splitlines()
        self.assertEqual(args[args.index("-port") + 1], "5554")
        self.assertEqual((self.state / "emulator.pid").read_text().splitlines()[2], "emulator-5554")

    def test_down_leaves_a_process_that_reused_the_recorded_pid(self):
        self.state.mkdir(parents=True)
        for recorded in ("{pid}\n", "{pid}\nMon Jan  1 00:00:00 2001\n"):
            with self.subTest(recorded=recorded):
                other = subprocess.Popen(["sleep", "30"])
                self.addCleanup(stop, other)
                (self.state / "emulator.pid").write_text(recorded.format(pid=other.pid))
                result = self.box.run(["tools/device/emu.sh", "down"])
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                time.sleep(0.2)
                self.assertIsNone(other.poll())

    def test_down_keeps_to_the_emulator_it_read_when_up_replaces_the_record(self):
        def start_of(pid):
            return subprocess.run(["ps", "-o", "lstart=", "-p", str(pid)], capture_output=True,
                                  text=True).stdout.strip()
        old = subprocess.Popen(["sleep", "60"])
        new = subprocess.Popen(["sleep", "60"])
        self.addCleanup(stop, old)
        self.addCleanup(stop, new)
        self.state.mkdir(parents=True)
        (self.state / "emulator.pid").write_text(f"{old.pid}\n{start_of(old.pid)}\nemulator-5554\n")
        replacement = f"{new.pid}\n{start_of(new.pid)}\nemulator-5556\n"
        (self.box.out / "replacement").write_text(replacement)
        (self.box.out / "old-pid").write_text(str(old.pid))
        write_exe(self.adb, f"""#!/bin/sh
case "$*" in *"emu kill"*) cp "$OUT/replacement" '{self.state}/emulator.pid'; touch "$OUT/swapped" ;; esac
""")
        write_exe(self.box.bin / "ps", """#!/bin/sh
case " $* " in *" $(cat "$OUT/old-pid") "*) [ ! -f "$OUT/swapped" ] || { echo 'Tue Jan  2 00:00:00 2001'; exit 0; } ;; esac
exec /bin/ps "$@"
""")
        started = time.monotonic()
        self.box.run(["tools/device/emu.sh", "down"], timeout=40)
        self.assertLess(time.monotonic() - started, 10)
        time.sleep(0.2)
        self.assertIsNone(old.poll())
        self.assertIsNone(new.poll())
        self.assertEqual((self.state / "emulator.pid").read_text(), replacement)

    def test_down_acts_on_the_one_record_it_read(self):
        def start_of(pid):
            return subprocess.run(["ps", "-o", "lstart=", "-p", str(pid)], capture_output=True,
                                  text=True).stdout.strip()
        old = subprocess.Popen(["sleep", "60"])
        new = subprocess.Popen(["sleep", "60"])
        self.addCleanup(stop, old)
        self.addCleanup(stop, new)
        self.state.mkdir(parents=True)
        (self.state / "emulator.pid").write_text(f"{old.pid}\n{start_of(old.pid)}\nemulator-5554\n")
        replacement = f"{new.pid}\n{start_of(new.pid)}\nemulator-5556\n"
        (self.box.out / "replacement").write_text(replacement)
        (self.box.out / "old-pid").write_text(str(old.pid))
        write_exe(self.adb, """#!/bin/sh
echo "$*" >> "$OUT/adb-calls"
""")
        # The first identity check sees the original emulator; right after it, another `up` replaces the
        # record and the original pid passes to a new process.
        write_exe(self.box.bin / "ps", f"""#!/bin/sh
if [ ! -f "$OUT/replaced" ]; then
    /bin/ps "$@"
    cp "$OUT/replacement" '{self.state}/emulator.pid'
    touch "$OUT/replaced"
    exit 0
fi
case " $* " in *" $(cat "$OUT/old-pid") "*) echo 'Tue Jan  2 00:00:00 2001'; exit 0 ;; esac
exec /bin/ps "$@"
""")
        started = time.monotonic()
        self.box.run(["tools/device/emu.sh", "down"], timeout=40)
        self.assertLess(time.monotonic() - started, 10)
        time.sleep(0.2)
        self.assertIsNone(old.poll())
        self.assertIsNone(new.poll())
        self.assertNotIn("emulator-5556", (self.box.out / "adb-calls").read_text())
        self.assertEqual((self.state / "emulator.pid").read_text(), replacement)

    def test_a_hanging_adb_call_ends_and_fails(self):
        write_exe(self.adb, "#!/bin/sh\nexec sleep 30\n")
        started = time.monotonic()
        result = self.box.run(["tools/device/emu.sh", "status"], timeout=40, RENKAN_ADB_TIMEOUT="2")
        self.assertLess(time.monotonic() - started, 8)
        self.assertIn("did not answer", result.stderr)
        self.assertNotEqual(result.returncode, 0)

    def test_up_does_not_boot_when_adb_cannot_list_devices(self):
        self.emulator_that_stays_up()
        write_exe(self.adb, "#!/bin/sh\nexit 1\n")
        result = self.box.run(["tools/device/emu.sh", "up"], timeout=30)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.box.out / "launched").exists())

    def test_rejects_an_adb_timeout_that_is_not_a_number(self):
        result = self.box.run(["tools/device/emu.sh", "status"], timeout=10, RENKAN_ADB_TIMEOUT="soon")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("RENKAN_ADB_TIMEOUT", result.stderr)

    def test_down_stops_waiting_when_the_pid_changes_hands(self):
        emulator = subprocess.Popen(["sleep", "60"])
        self.addCleanup(stop, emulator)
        start = subprocess.run(["ps", "-o", "lstart=", "-p", str(emulator.pid)], capture_output=True,
                               text=True).stdout.strip()
        self.state.mkdir(parents=True)
        (self.state / "emulator.pid").write_text(f"{emulator.pid}\n{start}\nemulator-5554\n")
        write_exe(self.adb, """#!/bin/sh
case "$*" in *"emu kill"*) touch "$OUT/swapped" ;; esac
""")
        write_exe(self.box.bin / "ps", """#!/bin/sh
if [ -f "$OUT/swapped" ]; then echo 'Tue Jan  2 00:00:00 2001'; else exec /bin/ps "$@"; fi
""")
        started = time.monotonic()
        self.box.run(["tools/device/emu.sh", "down"], timeout=40)
        self.assertLess(time.monotonic() - started, 10)
        time.sleep(0.2)
        self.assertIsNone(emulator.poll())

    def test_down_keeps_the_record_of_an_emulator_that_outlives_it(self):
        ready = self.box.out / "ignores-term"
        emulator = subprocess.Popen(["sh", "-c", f"trap '' TERM; : > '{ready}'; exec sleep 120"])
        self.addCleanup(stop, emulator)
        deadline = time.monotonic() + 10
        while not ready.exists():
            self.assertLess(time.monotonic(), deadline, "the stand-in emulator never ignored SIGTERM")
            time.sleep(0.05)
        start = subprocess.run(["ps", "-o", "lstart=", "-p", str(emulator.pid)], capture_output=True,
                               text=True).stdout.strip()
        self.state.mkdir(parents=True)
        record = f"{emulator.pid}\n{start}\nemulator-5554\n"
        (self.state / "emulator.pid").write_text(record)
        result = self.box.run(["tools/device/emu.sh", "down"], timeout=60)
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("still running", result.stderr)
        self.assertIsNone(emulator.poll())
        self.assertEqual((self.state / "emulator.pid").read_text(), record)

    def test_class_without_a_name_is_refused(self):
        result = self.box.run(["tools/device/emu.sh", "test", "--class"], timeout=10,
                              FAKE_DEVICES="emulator-5554\tdevice\n")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("--class", result.stderr)

    def test_device_tests_ignore_results_written_before_the_lock_was_taken(self):
        results = self.box.repo / "shared/build/outputs/androidTest-results/connected/debug"
        self.box.lock_that_runs(before=f"""mkdir -p '{results}'
printf '<testsuite name="old" tests="5" failures="0" errors="0"></testsuite>' > '{results}/TEST-old.xml'
sleep 1""")
        self.box.gradlew("")
        result = self.box.run(["tools/device/emu.sh", "test"], FAKE_DEVICES="emulator-5554\tdevice\n")
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn("No device tests ran", result.stderr)
        self.assertIn("--resource\nandroid-device\n", (self.box.out / "heavy-args").read_text())

    def test_device_tests_inside_a_slot_still_ask_for_the_device(self):
        write_exe(self.box.bin / "agent-heavy", "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$OUT/heavy-args\"\nexit 2\n")
        self.box.gradlew("echo ran > \"$OUT/ran\"\n")
        result = self.box.run(["tools/device/emu.sh", "test"], AGENT_HEAVY_HELD="1",
                              FAKE_DEVICES="emulator-5554\tdevice\n")
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn("--resource\nandroid-device\n", (self.box.out / "heavy-args").read_text())
        self.assertFalse((self.box.out / "ran").exists())

    def test_boot_fails_fast_when_the_emulator_exits(self):
        write_exe(self.emulator, """#!/bin/sh
case "$1" in -list-avds) echo renkan_test ;; *) echo 'PANIC: broken AVD'; exit 1 ;; esac
""")
        started = time.monotonic()
        result = self.box.run(["tools/device/emu.sh", "up"], timeout=60)
        self.assertNotEqual(result.returncode, 0)
        self.assertLess(time.monotonic() - started, 20)
        self.assertIn("exited", result.stdout + result.stderr)

    def test_down_leaves_an_emulator_it_did_not_start(self):
        result = self.box.run(["tools/device/emu.sh", "down"], FAKE_DEVICES="emulator-5554\tdevice\n")
        self.assertEqual(result.returncode, 1)
        self.assertIn("did not start", result.stdout + result.stderr)

    def test_down_without_an_emulator_is_a_no_op(self):
        result = self.box.run(["tools/device/emu.sh", "down"])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("No emulator started", result.stdout)

    def device_test(self, tests, failures, skipped=0):
        results = "shared/build/outputs/androidTest-results/connected/debug/emulator-5554"
        self.box.gradlew(f"""mkdir -p {results}
printf '<testsuites><testsuite name="x" tests="{tests}" failures="{failures}" errors="0" skipped="{skipped}"></testsuite></testsuites>' > {results}/TEST-x.xml
""")
        return self.box.run(["tools/device/emu.sh", "test", "--class", "app.renkan.reader.AndroidWebpTest"],
                            FAKE_DEVICES="emulator-5554\tdevice\n")

    def test_device_tests_fail_when_none_ran(self):
        result = self.device_test(0, 0)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("No device tests ran", result.stdout + result.stderr)

    def test_device_tests_that_were_all_skipped_did_not_run(self):
        result = self.device_test(1, 0, skipped=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("0 tests, 0 failed, 1 skipped", result.stdout)
        self.assertIn("No device tests ran", result.stderr)

    def test_device_tests_pass_with_results_and_focus_one_class(self):
        result = self.device_test(3, 0)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("3 tests", result.stdout)
        args = (self.box.out / "gradle-args").read_text().splitlines()
        self.assertIn(":shared:connectedAndroidDeviceTest", args)
        self.assertIn("-Pandroid.testInstrumentationRunnerArguments.class=app.renkan.reader.AndroidWebpTest", args)

    def test_device_test_failures_fail(self):
        self.assertNotEqual(self.device_test(3, 1).returncode, 0)


class DemoSourceTest(unittest.TestCase):
    def setUp(self):
        self.box = Sandbox()
        self.addCleanup(self.box.close)
        self.script = "tools/device/demo-source.py"
        shutil.copy2(HERE / "demo-source.py", self.box.repo / self.script)
        self.build = self.box.repo / "tools/device/demoSource/build"
        self.apk = self.build / "outputs/apk/release/demoSource-release.apk"
        self.apk.parent.mkdir(parents=True)
        self.apk.write_bytes(b"fixture apk")
        (self.build / "demo.der").write_bytes(b"certificate")
        self.calls = self.box.out / "calls"
        self.box.env["ANDROID_SERIAL"] = "fixture-target"
        write_exe(self.box.bin / "adb", """#!/bin/sh
[ "$1" = -s ] && [ "$2" = "${EXPECTED:-fixture-target}" ] && [ "$3" = reverse ] || exit 2
shift 3
echo "$*" >> "$OUT/calls"
case "$1" in
    --no-rebind)
        if [ -n "$CONFLICT" ]; then echo "$ANDROID_SERIAL busy" >&2; exit 1; fi
        echo "UsbFfs $2 $3" > "$OUT/rules" ;;
    --list) cat "$OUT/rules" ;;
    --remove) test "$2" = tcp:8080 ;;
    *) exit 2 ;;
esac
""")

    def start(self, *args, **env):
        proc = subprocess.Popen([sys.executable, "-B", self.script, "start", *args],
                                cwd=self.box.repo, env=dict(self.box.env, **env),
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        self.addCleanup(lambda: proc.poll() is None and stop(proc))
        self.assertTrue(select.select([proc.stdout], [], [], 10)[0], "server did not start")
        self.assertIn("http://127.0.0.1:8080/index.pb", proc.stdout.readline())
        mapping = self.calls.read_text().splitlines()[0].split()
        self.assertEqual(mapping[:2], ["--no-rebind", "tcp:8080"])
        self.port = int(mapping[2].split(":")[1])
        return proc

    def get(self, path, status=200):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        try:
            conn.request("GET", path)
            response = conn.getresponse()
            self.assertEqual(response.status, status)
            return response.read()
        finally:
            conn.close()

    def finish(self, proc, sig=signal.SIGINT):
        proc.send_signal(sig)
        out, err = proc.communicate(timeout=10)
        self.assertEqual(proc.returncode, 0, err)
        self.assertNotIn("fixture-target", out + err)
        self.assertNotIn("override", out + err)

    def test_catalog_downloads_and_restart(self):
        server = self.start("--delay", "0")
        catalog = gzip.decompress(self.get("/index.pb"))
        self.assertIn(b"app.renkan.fixture.offline", catalog)
        self.assertIn(b"http://127.0.0.1:8080/demo.apk", catalog)
        self.assertIn(hashlib.sha256(b"certificate").hexdigest().encode(), catalog)
        self.assertEqual(self.get("/demo.apk"), self.apk.read_bytes())
        self.assertTrue(self.get("/title").strip())
        self.assertEqual(self.get("/chapters").splitlines(), [b"6", b"5", b"4", b"3", b"2", b"1"])
        self.assertEqual(len(self.get("/chapters/1").splitlines()), 24)
        page = self.get("/chapters/1/1.png")
        self.assertTrue(page.startswith(b"\x89PNG\r\n\x1a\n"))
        self.assertNotEqual(page, self.get("/chapters/1/2.png"))
        self.assertNotEqual(page, self.get("/chapters/6/24.png"))
        for path in ("/chapters/7", "/chapters/1/25.png", "/demo.der", "/../demo.keystore"):
            self.get(path, 404)
        self.finish(server)
        self.assertEqual(self.calls.read_text().splitlines()[-1], "--remove tcp:8080")
        log = (self.box.repo / "build/demo-source/pages.log").read_text()
        self.assertIn("/chapters/1/1.png", log)
        self.assertNotIn("fixture-target", log)
        self.calls.unlink()
        server = self.start("--delay", "0.1")
        start = time.monotonic()
        self.assertEqual(page, self.get("/chapters/1/1.png"))
        self.assertGreaterEqual(time.monotonic() - start, 0.09)
        self.finish(server, signal.SIGTERM)

    def test_leaves_replaced_mapping_alone(self):
        server = self.start("--serial", "override", EXPECTED="override")
        (self.box.out / "rules").write_text("UsbFfs tcp:8080 tcp:1\n")
        self.finish(server)
        self.assertNotIn("--remove", self.calls.read_text())

    def test_releases_mapping_when_printing_the_address_fails(self):
        reader, writer = os.pipe()
        os.close(reader)
        try:
            result = subprocess.run([sys.executable, "-B", self.script, "start"], cwd=self.box.repo,
                                    env=self.box.env, stdout=writer, stderr=subprocess.PIPE, timeout=10)
        finally:
            os.close(writer)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.calls.read_text().splitlines()[-1], "--remove tcp:8080")

    def test_conflict_does_not_remove_or_disclose_device(self):
        result = self.box.run([sys.executable, "-B", self.script, "start"], CONFLICT="1")
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn("fixture-target", result.stdout + result.stderr)
        self.assertNotIn("--remove", self.calls.read_text())

    def test_needs_explicit_device_and_built_apk(self):
        for env in ({"ANDROID_SERIAL": ""}, {"ANDROID_SERIAL": "fixture-target"}):
            if env["ANDROID_SERIAL"]:
                self.apk.unlink()
            result = self.box.run([sys.executable, "-B", self.script, "start"], **env)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(self.calls.exists())


if __name__ == "__main__":
    unittest.main()

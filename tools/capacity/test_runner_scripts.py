"""Checks host argument handling and instrumentation completion without starting a device or Gradle."""

import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

HERE = Path(__file__).parent


def shell_function(script, name):
    return re.search(rf"^{name}\(\) \{{\n.*?^\}}", script, re.M | re.S).group(0)


class RunnerScriptsTest(unittest.TestCase):
    def emulator_target(self, devices, package="app.renkan.shared.test", selected="", aapt_status=0):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            adb = root / "platform-tools" / "adb"
            adb.parent.mkdir()
            adb.write_text("""#!/bin/sh
if [ "$1" = devices ]; then
    printf '%s\\n' "$DEVICES"
else
    printf '%s %s\\n' "$ANDROID_SERIAL" "$*" >> "$OUT/calls"
fi
""")
            adb.chmod(0o755)
            aapt = root / "build-tools" / "36.0.0" / "aapt"
            aapt.parent.mkdir(parents=True)
            aapt.write_text("""#!/bin/sh
printf "package: name='%s' versionCode='1'\\n" "$APK_PACKAGE"
exit "$AAPT_STATUS"
""")
            aapt.chmod(0o755)
            (root / "calls").touch()
            result = subprocess.run(
                ["sh", str(HERE / "run-emulator.sh")], capture_output=True, text=True,
                env=dict(os.environ, ANDROID_HOME=directory, ANDROID_SERIAL=selected, APK=str(adb), APK_PACKAGE=package,
                         AAPT_STATUS=str(aapt_status), DEVICES=devices, OUT=directory, HEAPS="128", RUNS="0"),
            )
            return result, (root / "calls").read_text().splitlines()

    def test_emulator_runner_does_not_use_an_attached_phone(self):
        result, calls = self.emulator_target("phone\tdevice")
        self.assertEqual([], calls)
        self.assertNotEqual(0, result.returncode)

    def test_emulator_runner_refuses_a_normal_heap_apk_even_with_an_emulator(self):
        result, calls = self.emulator_target("emulator-5554\tdevice", package="app.renkan.shared.capacity")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual([], calls)

    def test_emulator_runner_rejects_partial_badging_output(self):
        result, calls = self.emulator_target("emulator-5554\tdevice", aapt_status=1)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual([], calls)

    def test_a_serial_selects_one_of_two_emulators(self):
        result, calls = self.emulator_target("emulator-5554\tdevice\nemulator-5556\tdevice", selected="emulator-5556")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(any(" install " in call for call in calls))
        self.assertTrue(all(call.startswith("emulator-5556 ") for call in calls), calls)

    def test_emulator_runner_refuses_an_ambiguous_or_conflicting_target(self):
        for devices, selected in (("emulator-5554\tdevice\nemulator-5556\tdevice", ""),
                                  ("phone\tdevice\nemulator-5554\tdevice", "phone")):
            result, calls = self.emulator_target(devices, selected=selected)
            self.assertNotEqual(0, result.returncode)
            self.assertEqual([], calls)

    def test_emulator_runner_pins_all_device_commands_to_the_selected_emulator(self):
        result, calls = self.emulator_target("phone\tdevice\nemulator-5554\tdevice")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(any(" install " in call for call in calls))
        self.assertTrue(all(call.startswith("emulator-5554 ") for call in calls), calls)

    def test_desktop_heaps_normalize_whitespace(self):
        script = (HERE / "run-desktop.sh").read_text()
        line = next(line for line in script.splitlines() if line.startswith("heaps="))
        result = subprocess.check_output(["sh", "-c", line + '\nprintf "%s" "$heaps"'], env=dict(os.environ, HEAPS=" 512  1024\t2048 \n"), text=True)
        self.assertEqual("512,1024,2048", result)

    def test_absolute_paths_are_preserved_and_relative_paths_are_rooted(self):
        for script_name in ("run-desktop.sh", "run-emulator.sh"):
            script = (HERE / script_name).read_text()
            for name in ("OUT", "APK") if script_name == "run-emulator.sh" else ("OUT",):
                line = next(line for line in script.splitlines() if line.startswith(f'case "${name}"'))
                for original, expected in (("/tmp/absolute", "/tmp/absolute"), ("relative", "/root/relative")):
                    result = subprocess.check_output(["sh", "-c", line + f'\nprintf "%s" "${name}"'], env=dict(os.environ, root="/root", **{name: original}), text=True)
                    self.assertEqual(expected, result)

    def instrument(self, output, exit_code):
        script = (HERE / "run-emulator.sh").read_text()
        with tempfile.TemporaryDirectory() as directory:
            adb = Path(directory) / "adb"
            adb.write_text('#!/bin/sh\nprintf "%s\\n" "$MOCK_OUTPUT"\nexit "$MOCK_EXIT"\n')
            adb.chmod(0o755)
            code = shell_function(script, "instrument") + '''
now() { printf now; }
sleep() { :; }
kill() { return 1; }
instrument 30 am instrument || true
printf '%s' "$INSTRUMENT_FAILED"
'''
            return subprocess.check_output(["sh", "-c", code], env=dict(os.environ, ADB=str(adb), OUT=directory, MOCK_OUTPUT=output, MOCK_EXIT=str(exit_code)), text=True)

    def test_result_followed_by_nonzero_exit_fails(self):
        self.assertEqual("1", self.instrument("OK (1 test)", 1))

    def test_missing_completion_marker_fails(self):
        self.assertEqual("1", self.instrument("INSTRUMENTATION_RESULT: shortMsg=Process crashed.", 0))

    def test_completed_instrumentation_passes(self):
        self.assertEqual("0", self.instrument("OK (1 test)", 0))


if __name__ == "__main__":
    unittest.main()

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

from __future__ import annotations

import contextlib
import io
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import check_compiled


class CheckCompiledTest(unittest.TestCase):
    def decide(self, outcome: str, log: str | None) -> str:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "test-and-build.log"
            if log is not None:
                path.write_text(log)
            output = io.StringIO()
            with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(0, check_compiled.main(["--outcome", outcome, str(path)]))
            return output.getvalue()

    def test_a_successful_build_compiled_whatever_its_log_says(self):
        log = "> Task :shared:compileKotlinJvm FAILED\n"
        self.assertEqual("compiled=true\n", self.decide("success", log))
        self.assertEqual("compiled=true\n", self.decide("success", None))

    def test_a_successful_build_does_not_read_its_log(self):
        with mock.patch.object(Path, "read_text", side_effect=AssertionError("the log was read")):
            self.assertEqual("compiled=true\n", self.decide("success", "> Task :shared:jvmTest FAILED\n"))

    def test_a_failed_build_whose_log_cannot_be_read_did_not_compile(self):
        with mock.patch.object(Path, "read_text", side_effect=PermissionError("denied")):
            self.assertEqual("compiled=false\n", self.decide("failure", "> Task :shared:jvmTest FAILED\n"))

    def test_failed_test_tasks_alone_compiled(self):
        log = ("> Task :shared:compileTestKotlinJvm\n"
               "> Task :shared:jvmTest FAILED\n"
               "> Task :shared:testAndroidHostTest FAILED\n"
               "> Task :androidApp:testDebugUnitTest FAILED\n")
        self.assertEqual("compiled=true\n", self.decide("failure", log))

    def test_a_failed_compile_task_did_not_compile(self):
        log = "> Task :shared:jvmTest FAILED\n> Task :desktopApp:compileKotlin FAILED\n"
        self.assertEqual("compiled=false\n", self.decide("failure", log))

    def test_a_failed_manifest_or_resource_task_did_not_compile(self):
        for task in (":shared:processAndroidMainManifest", ":androidApp:mergeDebugResources",
                     ":androidApp:processDebugResources"):
            with self.subTest(task=task):
                self.assertEqual("compiled=false\n", self.decide("failure", f"> Task {task} FAILED\n"))

    def test_a_failure_that_names_no_task_did_not_compile(self):
        self.assertEqual("compiled=false\n", self.decide("failure", "FAILURE: Build failed with an exception.\n"))
        self.assertEqual("compiled=false\n", self.decide("failure", ""))
        self.assertEqual("compiled=false\n", self.decide("failure", None))

    def test_a_test_task_of_another_project_is_not_a_test_task(self):
        self.assertEqual("compiled=false\n", self.decide("failure", "> Task :desktopApp:jvmTest FAILED\n"))

    def test_only_whole_task_lines_count(self):
        log = "> Task :shared:jvmTest FAILED\n  > Task :shared:compileKotlinJvm FAILED in a test's output\n"
        self.assertEqual("compiled=true\n", self.decide("failure", log))


if __name__ == "__main__":
    unittest.main()

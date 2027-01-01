import contextlib
import io
import unittest

import select_jobs


class SelectJobsTest(unittest.TestCase):
    def selected(self, path: str) -> set[str]:
        return {job for job, causes in select_jobs.select([path]).items() if causes}

    def test_shared_code_for_every_platform_selects_both(self):
        self.assertEqual({"windows", "apple"}, self.selected("shared/src/commonMain/kotlin/app/renkan/Page.kt"))
        self.assertEqual({"windows", "apple"}, self.selected("shared/build.gradle.kts"))

    def test_jvm_only_code_skips_apple(self):
        self.assertEqual({"windows"}, self.selected("shared/src/jvmTest/kotlin/app/renkan/ReaderTest.kt"))
        self.assertEqual({"windows"}, self.selected("shared/src/jvmAndAndroidMain/kotlin/app/renkan/Index.kt"))
        self.assertEqual({"windows"}, self.selected("shared/src/capacityTest/kotlin/app/renkan/Harness.kt"))

    def test_any_shared_code_selects_windows(self):
        self.assertEqual({"windows"}, self.selected("shared/src/androidMain/kotlin/app/renkan/Imaging.kt"))
        self.assertEqual({"windows", "apple"}, self.selected("shared/src/iosMain/kotlin/app/renkan/RenkanViewController.kt"))

    def test_the_android_app_selects_neither(self):
        self.assertEqual(set(), self.selected("androidApp/src/main/AndroidManifest.xml"))

    def test_apple_code_skips_windows(self):
        self.assertEqual({"apple"}, self.selected("iosApp/iosApp/ContentView.swift"))
        self.assertEqual({"apple"}, self.selected("gradlew"))

    def test_desktop_code_skips_apple(self):
        self.assertEqual({"windows"}, self.selected("desktopApp/src/main/kotlin/app/renkan/desktop/Main.kt"))
        self.assertEqual({"windows"}, self.selected("gradlew.bat"))
        self.assertEqual({"windows"}, self.selected(".github/scripts/RenkanWindows.psm1"))

    def test_a_star_stays_in_the_top_folder(self):
        self.assertEqual({"windows", "apple"}, self.selected("settings.gradle.kts"))
        self.assertEqual(set(), self.selected("tools/device/demoSource/build.gradle.kts"))

    def test_build_inputs_and_the_workflow_select_both(self):
        for path in ["gradle/libs.versions.toml", "gradle.properties", ".github/workflows/ci.yml",
                     ".github/scripts/select_jobs.py", ".github/scripts/report_tests.py"]:
            self.assertEqual({"windows", "apple"}, self.selected(path), path)

    def test_every_build_script_that_gradle_configures_selects_both(self):
        for path in ["androidApp/build.gradle.kts", "desktopApp/build.gradle.kts", "settings.gradle.kts",
                     "build.gradle.kts"]:
            self.assertEqual({"windows", "apple"}, self.selected(path), path)

    def test_the_windows_shard_inputs_select_windows(self):
        for path in [".github/windows-jvm-test-shard.txt", ".github/jvm-test-skips.txt",
                     ".github/scripts/check_test_shards.py"]:
            self.assertEqual({"windows"}, self.selected(path), path)

    def test_line_endings_select_both(self):
        self.assertEqual({"windows", "apple"}, self.selected(".gitattributes"))

    def test_the_linux_compile_check_selects_neither(self):
        self.assertEqual(set(), self.selected(".github/scripts/check_compiled.py"))

    def test_the_rerun_workflow_and_its_script_select_neither(self):
        for path in [".github/workflows/apple-rerun.yml", ".github/scripts/rerun_unstarted.py",
                     ".github/scripts/test_rerun_unstarted.py"]:
            self.assertEqual(set(), self.selected(path), path)

    def test_each_workflow_selects_its_own_job(self):
        self.assertEqual({"windows"}, self.selected(".github/workflows/windows.yml"))
        self.assertEqual({"apple"}, self.selected(".github/workflows/apple.yml"))

    def test_docs_select_nothing(self):
        self.assertEqual(set(), self.selected("docs/building.md"))
        self.assertEqual(set(), self.selected("README.md"))

    def test_a_similar_name_is_not_a_match(self):
        self.assertEqual(set(), self.selected("gradle.properties.bak"))
        self.assertEqual(set(), self.selected("sharedx/file.kt"))

    def test_all_selects_every_job(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(0, select_jobs.main(["--all"]))
        self.assertEqual("windows=true\napple=true\n", output.getvalue())


if __name__ == "__main__":
    unittest.main()

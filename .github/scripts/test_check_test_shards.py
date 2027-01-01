import contextlib
import io
import tempfile
import unittest
from pathlib import Path

import check_test_shards


def write_results(folder: Path, **classes: list[str]) -> Path:
    """Writes one JUnit XML file per class; a test name ending in `!` is written as skipped."""
    folder.mkdir()
    for name, tests in classes.items():
        cases = "".join(
            f'<testcase name="{test.rstrip("!")}" classname="app.{name}"><skipped/></testcase>' if test.endswith("!")
            else f'<testcase name="{test}" classname="app.{name}"/>'
            for test in tests
        )
        (folder / f"TEST-app.{name}.xml").write_text(f'<testsuite name="{name}">{cases}</testsuite>')
    return folder


class CheckTestShardsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.inventory = write_results(self.root / "linux", A=["one", "two"], B=["three"], C=["four!"])
        self.skips = self.root / "skips.txt"
        self.skips.write_text("# header\nlinux app.C.four Needs macOS.\nwindows app.C.four Needs macOS.\n")
        self.shard_list = self.root / "shard.txt"
        self.shard_list.write_text("# header\napp.A\n")

    def check(self, *shards: Path) -> tuple[int, str]:
        output = io.StringIO()
        arguments = ["--skips", str(self.skips), "--os", "linux", "--shard-list", str(self.shard_list)]
        if shards:
            arguments += ["--shard-os", "windows", "--shards", *map(str, shards)]
        with contextlib.redirect_stdout(output):
            status = check_test_shards.main([*arguments, "--inventory", str(self.inventory)])
        return status, output.getvalue()

    def test_shards_that_split_the_inventory_with_the_baseline_skips_pass(self):
        first = write_results(self.root / "first", A=["one", "two"])
        second = write_results(self.root / "second", B=["three"], C=["four!"])
        status, output = self.check(first, second)
        self.assertEqual(0, status, output)

    def test_the_inventory_alone_passes_when_its_skips_match_the_baseline(self):
        status, output = self.check()
        self.assertEqual(0, status, output)

    def test_a_shard_skip_the_baseline_lacks_fails(self):
        first = write_results(self.root / "first", A=["one", "two!"])
        second = write_results(self.root / "second", B=["three"], C=["four!"])
        status, output = self.check(first, second)
        self.assertEqual(1, status)
        self.assertIn("::error::app.A.two skipped in the windows shards, but the skip baseline does not list it", output)

    def test_an_inventory_skip_the_baseline_lacks_fails(self):
        self.skips.write_text("windows app.C.four Needs macOS.\n")
        status, output = self.check()
        self.assertEqual(1, status)
        self.assertIn("::error::app.C.four skipped in", output)

    def test_a_baseline_skip_that_now_runs_fails(self):
        first = write_results(self.root / "first", A=["one", "two"])
        second = write_results(self.root / "second", B=["three"], C=["four"])
        status, output = self.check(first, second)
        self.assertEqual(1, status)
        self.assertIn("::error::app.C.four is in the skip baseline but did not skip in the windows shards", output)

    def test_a_baseline_line_without_a_reason_is_refused(self):
        self.skips.write_text("linux app.C.four\n")
        status, output = self.check()
        self.assertEqual(1, status)
        self.assertIn("::error::", output)
        self.assertIn("why it skips", output)

    def test_a_shard_list_entry_that_names_no_class_fails(self):
        self.shard_list.write_text("app.A\napp.Gone\n")
        status, output = self.check()
        self.assertEqual(1, status)
        self.assertIn("::error::", output)
        self.assertIn("names app.Gone, which is no test class", output)

    def test_a_shard_list_that_names_a_class_twice_is_refused(self):
        self.shard_list.write_text("# header\napp.A\napp.A\n")
        status, output = self.check()
        self.assertEqual(1, status)
        self.assertIn("::error::", output)
        self.assertIn("shard.txt:3 lists app.A twice", output)

    def test_a_class_no_shard_ran_fails(self):
        first = write_results(self.root / "first", A=["one", "two"])
        second = write_results(self.root / "second", C=["four!"])
        status, output = self.check(first, second)
        self.assertEqual(1, status)
        self.assertIn("::error::app.B.three ran in no shard", output)

    def test_one_missing_test_fails(self):
        first = write_results(self.root / "first", A=["one"])
        second = write_results(self.root / "second", B=["three"], C=["four!"])
        status, output = self.check(first, second)
        self.assertEqual(1, status)
        self.assertIn("::error::app.A.two ran in no shard", output)

    def test_a_test_in_two_shards_fails(self):
        first = write_results(self.root / "first", A=["one", "two"], B=["three"])
        second = write_results(self.root / "second", B=["three"], C=["four!"])
        status, output = self.check(first, second)
        self.assertEqual(1, status)
        self.assertIn("app.B.three ran in", output)

    def test_a_test_the_inventory_lacks_fails(self):
        first = write_results(self.root / "first", A=["one", "two", "five"])
        second = write_results(self.root / "second", B=["three"], C=["four!"])
        status, output = self.check(first, second)
        self.assertEqual(1, status)
        self.assertIn("app.A.five ran in", output)

    def test_a_shard_with_no_results_fails(self):
        first = write_results(self.root / "first", A=["one", "two"], B=["three"], C=["four!"])
        second = write_results(self.root / "second")
        status, output = self.check(first, second)
        self.assertEqual(1, status)
        self.assertIn("::error::", output)
        self.assertIn("second holds no JUnit XML files", output)

    def test_a_shard_whose_results_hold_no_tests_fails(self):
        first = write_results(self.root / "first", A=["one", "two"], B=["three"], C=["four!"])
        second = write_results(self.root / "second", D=[])
        status, output = self.check(first, second)
        self.assertEqual(1, status)
        self.assertIn("ran no tests", output)

    def test_a_missing_inventory_folder_fails_instead_of_counting_no_tests(self):
        self.inventory = self.root / "jvm-test-results-linux"
        status, output = self.check()
        self.assertEqual(1, status)
        self.assertIn("::error::", output)
        self.assertIn("jvm-test-results-linux holds no JUnit XML files", output)

    def test_a_test_case_without_a_classname_fails(self):
        (self.inventory / "TEST-app.D.xml").write_text('<testsuite name="D"><testcase name="five"/></testsuite>')
        status, output = self.check()
        self.assertEqual(1, status)
        self.assertIn("without a classname or a name", output)

    def test_a_test_name_with_a_dot_keeps_its_class(self):
        cases = '<testcase name="case[1.5]" classname="app.D"/>'
        (self.inventory / "TEST-app.D.xml").write_text(f'<testsuite name="D">{cases}</testsuite>')
        self.shard_list.write_text("app.A\napp.D\n")
        status, output = self.check()
        self.assertEqual(0, status, output)


if __name__ == "__main__":
    unittest.main()

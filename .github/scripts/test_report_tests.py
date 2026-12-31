import tempfile
import time
import unittest
from pathlib import Path

import report_tests

SOURCES = [
    "shared/src/commonTest/kotlin/app/renkan/library/storage/SiteOriginTest.kt",
    "shared/src/jvmTest/kotlin/app/renkan/reader/ReaderSessionTest.kt",
]

# Trimmed from the results of a deliberately broken SiteOriginTest on the JVM and on the iOS simulator.
JVM_RESULTS = """<testsuite name="SiteOriginTest[jvm]" tests="2" failures="1">
  <testcase name="everyAddressOfOneSiteHasTheSameOrigin[jvm]" classname="app.renkan.library.storage.SiteOriginTest">
    <failure message="org.junit.ComparisonFailure: https://manga.example expected:&lt;...[.broken]&gt; but was:&lt;...[]&gt;"
      type="org.junit.ComparisonFailure">org.junit.ComparisonFailure: https://manga.example
\tat org.junit.Assert.assertEquals(Assert.java:117)
\tat kotlin.test.AssertionsKt__AssertionsKt.assertEquals(Assertions.kt:83)
\tat app.renkan.library.storage.SiteOriginTest.everyAddressOfOneSiteHasTheSameOrigin(SiteOriginTest.kt:14)
\tat java.base/java.lang.reflect.Method.invoke(Method.java:580)
</failure>
  </testcase>
  <testcase name="addressThatIsEncodedOnlyWhenItIsSentHasItsOrigin[jvm]" classname="app.renkan.library.storage.SiteOriginTest"/>
</testsuite>
"""

NATIVE_RESULTS = """<testsuite name="iosSimulatorArm64Test.app.renkan.library.storage.SiteOriginTest" tests="1" failures="1">
  <testcase name="everyAddressOfOneSiteHasTheSameOrigin[iosSimulatorArm64]"
    classname="iosSimulatorArm64Test.app.renkan.library.storage.SiteOriginTest">
    <failure message="kotlin.AssertionError: https://manga.example. Expected &lt;https://manga.example.broken&gt;"
      type="kotlin.AssertionError">kotlin.AssertionError: https://manga.example
\tat kotlin.test#assertEquals(Unknown Source)
\tat app.renkan.library.storage.SiteOriginTest#everyAddressOfOneSiteHasTheSameOrigin(Unknown Source)
</failure>
  </testcase>
</testsuite>
"""

LAMBDA_RESULTS = """<testsuite name="ReaderSessionTest[jvm]" tests="1" errors="1">
  <testcase name="opensTheFirstPage[jvm]" classname="app.renkan.reader.ReaderSessionTest">
    <error message="java.lang.IllegalStateException: closed" type="java.lang.IllegalStateException">java.lang.IllegalStateException: closed
\tat app.renkan.reader.ReaderSession.open(ReaderSession.kt:300)
\tat app.renkan.reader.ReaderSessionTest$opensTheFirstPage$1.invokeSuspend(ReaderSessionTest.kt:88)
</error>
  </testcase>
</testsuite>
"""


class ReportTestsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def results(self, task: str, text: str) -> Path:
        folder = self.root / "shared" / "build" / "test-results" / task
        folder.mkdir(parents=True, exist_ok=True)
        (folder / f"TEST-{len(list(folder.iterdir()))}.xml").write_text(text)
        return folder

    def test_a_jvm_failure_names_its_line_and_a_command_for_that_test(self):
        [failure], _ = report_tests.failures(self.results("jvmTest", JVM_RESULTS), SOURCES, self.root)
        self.assertEqual("shared/src/commonTest/kotlin/app/renkan/library/storage/SiteOriginTest.kt:14", failure.location)
        self.assertEqual(
            "./gradlew :shared:jvmTest --tests "
            "app.renkan.library.storage.SiteOriginTest.everyAddressOfOneSiteHasTheSameOrigin",
            failure.command(),
        )
        self.assertIn("ComparisonFailure", failure.message)

    def test_a_simulator_failure_names_its_file_and_the_class_without_the_task(self):
        [failure], _ = report_tests.failures(self.results("iosSimulatorArm64Test", NATIVE_RESULTS), SOURCES, self.root)
        self.assertEqual("shared/src/commonTest/kotlin/app/renkan/library/storage/SiteOriginTest.kt", failure.location)
        self.assertEqual(
            "./gradlew :shared:iosSimulatorArm64Test --tests "
            "app.renkan.library.storage.SiteOriginTest.everyAddressOfOneSiteHasTheSameOrigin",
            failure.command(),
        )

    def test_an_error_in_a_lambda_points_at_the_test_not_the_code_under_test(self):
        [failure], _ = report_tests.failures(self.results("jvmTest", LAMBDA_RESULTS), SOURCES, self.root)
        self.assertEqual("shared/src/jvmTest/kotlin/app/renkan/reader/ReaderSessionTest.kt:88", failure.location)

    def test_the_report_lists_failures_and_the_time_against_the_budget(self):
        folder = self.results("jvmTest", JVM_RESULTS)
        text = report_tests.report([folder, self.root / "absent"], 20, time.time() - 25 * 60, self.root)
        self.assertIn("### 1 failed test\n", text)
        self.assertIn("over its budget of 20 minutes", text)

    def test_a_file_two_source_sets_share_is_the_one_of_the_failed_task(self):
        sources = [
            "shared/src/iosTest/kotlin/app/renkan/library/storage/SiteOriginTest.kt",
            "shared/src/jvmTest/kotlin/app/renkan/library/storage/SiteOriginTest.kt",
        ]
        [jvm], _ = report_tests.failures(self.results("jvmTest", JVM_RESULTS), sources, self.root)
        self.assertEqual("shared/src/jvmTest/kotlin/app/renkan/library/storage/SiteOriginTest.kt:14", jvm.location)
        [native], _ = report_tests.failures(self.results("iosSimulatorArm64Test", NATIVE_RESULTS), sources, self.root)
        self.assertEqual("shared/src/iosTest/kotlin/app/renkan/library/storage/SiteOriginTest.kt", native.location)

    def test_the_summary_shows_markup_in_a_failure_as_written(self):
        results = JVM_RESULTS.replace("expected:&lt;...[.broken]&gt;", "expected:&lt;b&gt; `x` [link](y)")
        text = report_tests.report([self.results("jvmTest", results)], 20, None, self.root)
        self.assertIn("``org.junit.ComparisonFailure: https://manga.example expected:<b> `x` [link](y) but was:<...[]>``", text)

    def test_a_test_name_with_a_quote_is_quoted_for_the_shell(self):
        failure = report_tests.Failure("jvmTest", "shared", "app.A", "it's done[jvm]", "", "")
        self.assertEqual("./gradlew :shared:jvmTest --tests 'app.A.it'\"'\"'s done'", failure.command())

    def test_a_cut_off_results_file_is_named_and_the_others_still_report(self):
        folder = self.results("jvmTest", JVM_RESULTS)
        self.results("jvmTest", JVM_RESULTS[:200])
        text = report_tests.report([folder], 20, None, self.root)
        self.assertIn("### 1 failed test\n", text)
        self.assertIn("### Results that could not be read", text)
        self.assertIn("TEST-1.xml", text)

    def test_two_failures_are_counted_in_the_plural(self):
        folder = self.results("jvmTest", JVM_RESULTS)
        self.results("jvmTest", LAMBDA_RESULTS)
        self.assertIn("### 2 failed tests\n", report_tests.report([folder], 20, None, self.root))

    def test_passing_tests_report_only_the_time(self):
        folder = self.results("jvmTest", '<testsuite><testcase name="a" classname="app.A"/></testsuite>')
        text = report_tests.report([folder], 20, time.time() - 60, self.root)
        self.assertNotIn("failed", text)
        self.assertIn("within its budget of 20 minutes", text)


if __name__ == "__main__":
    unittest.main()

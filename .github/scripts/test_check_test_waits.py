"""Tests of check_test_waits.py. Run with: python3 -m unittest discover -s .github/scripts -p 'test_*.py'"""

import contextlib
import io
import subprocess
import tempfile
import unittest
from pathlib import Path

import check_test_waits as checker

REPOSITORY = Path(__file__).resolve().parents[2]


class Tree:
    """A repository with test sources and a baseline of its own."""

    def __init__(self, root):
        self.root = Path(root)
        (self.root / ".github/scripts").mkdir(parents=True)
        self.baseline("")

    def source(self, relative, text):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")

    def baseline(self, text):
        (self.root / ".github/scripts" / checker.BASELINE_NAME).write_text(text, encoding="utf-8")

    def problems(self):
        return checker.check(self.root, self.root / ".github/scripts" / checker.BASELINE_NAME)

    def run(self, *arguments):
        with contextlib.redirect_stderr(io.StringIO()) as errors:
            status = checker.main(["--root", str(self.root), *arguments])
        self.errors = errors.getvalue()
        return status

    def commit(self):
        """Commits the tree as it is and returns the commit."""
        git = ["git", "-C", str(self.root), "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "-c", "commit.gpgsign=false"]
        if not (self.root / ".git").exists():
            subprocess.run([*git, "init", "-q"], check=True)
        subprocess.run([*git, "add", "-A"], check=True)
        subprocess.run([*git, "commit", "-q", "--allow-empty", "-m", "state"], check=True)
        return subprocess.run([*git, "rev-parse", "HEAD"], check=True, capture_output=True, text=True).stdout.strip()


TEST_FILE = "shared/src/jvmTest/kotlin/app/renkan/ExampleTest.kt"


class CheckTestWaitsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.tree = Tree(directory.name)

    def test_the_repository_matches_its_baseline(self):
        problems = checker.check(REPOSITORY, REPOSITORY / ".github/scripts" / checker.BASELINE_NAME)
        self.assertEqual([], problems)

    def test_each_kind_of_wait_is_refused_when_new(self):
        for kind, line in [
            ("sleep", "Thread.sleep(100)"),
            ("spin", "while (!done) Thread.onSpinWait()"),
            ("timed-await", "gate.await(10, TimeUnit.SECONDS)"),
            ("timed-await", "if (armed) release.await(5, java.util.concurrent.TimeUnit.SECONDS)"),
            ("timed-await", "respond = { release.await(20, SECONDS) }"),
            ("timed-await", "pageGates[name]?.await(10, TimeUnit.MILLISECONDS)"),
            ("timed-await", "release.await(\n        5,\n        TimeUnit.SECONDS,\n    )"),
            ("timed-await", "release\n        .await(5, TimeUnit.SECONDS)"),
            ("timed-await", "release.await(timeout.toLong(), TimeUnit.SECONDS)"),
            ("timed-await", "thread { started.countDown(); release.await(5, TimeUnit.SECONDS) }"),
            ("timed-await", "Thread { release.await(5, TimeUnit.SECONDS) }.start()"),
            ("timed-await", "respond = { _ -> release.await(5, TimeUnit.SECONDS) }"),
            ("sleep", "val quote = '\"'; Thread.sleep(1)"),
            ("sleep", 'val text = "${name.trim()}"; Thread.sleep(1)'),
            ("reflection", 'val saves = ReaderSession::class.java.getDeclaredField("saves")'),
            ("reflection", 'val work = sources.privateField("work") as Job'),
        ]:
            with self.subTest(line=line):
                self.tree.source(TEST_FILE, f"fun example() {{\n    {line}\n}}\n")
                problems = self.tree.problems()
                self.assertEqual(1, len(problems), problems)
                self.assertIn(f"new {kind} wait", problems[0])
                self.assertEqual(1, self.tree.run())

    def test_timed_awaits_whose_result_is_used_pass(self):
        self.tree.source(TEST_FILE, "\n".join([
            "check(release.await(10, SECONDS))",
            'assertTrue(waiting.await(10, TimeUnit.SECONDS), "the provider call should wait")',
            "accepted.complete(taken.await(5, TimeUnit.SECONDS))",
            "val opened = latch.await(1, TimeUnit.SECONDS)",
            "if (!latch.await(1, TimeUnit.SECONDS)) error(\"shut\")",
            "return gate.await(timeout.inWholeNanoseconds, TimeUnit.NANOSECONDS)",
            "latch.await(1, TimeUnit.SECONDS) && other",
            "assertTrue(withContext(Dispatchers.IO) { latch.await(10, TimeUnit.SECONDS) }, name)",
            "assertTrue(\n    latch.await(\n        1,\n        TimeUnit.SECONDS,\n    ),\n)",
            "val ok = run {\n    started.countDown()\n    latch.await(1, TimeUnit.SECONDS)\n}",
            "val barrier = CyclicBarrier(2)",
            "barrier.await(10, java.util.concurrent.TimeUnit.SECONDS)",
            "gate.await()",
            "gate.pass(10.seconds)",
        ]) + "\n")
        self.assertEqual([], self.tree.problems())

    def test_waits_in_comments_strings_and_other_source_sets_pass(self):
        self.tree.source(TEST_FILE, "\n".join([
            "// Thread.sleep(5) would race here.",
            '/** privateField("x") */',
            "/**",
            " * Thread.onSpinWait()",
            " */",
            "/* nested /* Thread.sleep(1) */ still a comment: Thread.sleep(2) */",
            'val ok = done // latch.await(1, TimeUnit.SECONDS) once raced here',
            'fail("Thread.sleep(5) is not a signal: ${reason}")',
            'val script = """',
            "    latch.await(1, TimeUnit.SECONDS)",
            '    """',
            "val dollar = '$'",
        ]) + "\n")
        self.tree.source("shared/src/jvmMain/kotlin/app/renkan/Main.kt", "Thread.sleep(5)\n")
        self.assertEqual([], self.tree.problems())

    def test_a_listed_wait_passes_and_a_second_copy_of_it_does_not(self):
        self.tree.source(TEST_FILE, "Thread.sleep(2)\n")
        self.tree.baseline(f"# a comment\n{TEST_FILE}\tsleep\tThread.sleep(2)\n")
        self.assertEqual([], self.tree.problems())
        self.assertEqual(0, self.tree.run())

        self.tree.source(TEST_FILE, "Thread.sleep(2)\n    Thread.sleep(2)\n")
        problems = self.tree.problems()
        self.assertEqual(1, len(problems), problems)
        self.assertIn("new sleep wait (1x)", problems[0])

    def test_a_baseline_line_the_tree_no_longer_has_fails_as_stale(self):
        self.tree.source(TEST_FILE, "gate.pass(10.seconds)\n")
        self.tree.baseline(f"{TEST_FILE}\ttimed-await\tgate.await(10, TimeUnit.SECONDS)\n")
        problems = self.tree.problems()
        self.assertEqual(1, len(problems), problems)
        self.assertIn("stale entry", problems[0])
        self.assertEqual(1, self.tree.run())

    def test_a_wait_added_with_its_baseline_line_fails_against_the_base(self):
        self.tree.source(TEST_FILE, "Thread.sleep(2)\n")
        self.tree.baseline(f"{TEST_FILE}\tsleep\tThread.sleep(2)\n")
        base = self.tree.commit()
        self.tree.source(TEST_FILE, "Thread.sleep(2)\nThread.sleep(100)\nThread.sleep(2)\n")
        self.tree.baseline(f"{TEST_FILE}\tsleep\tThread.sleep(2)\n" * 2 + f"{TEST_FILE}\tsleep\tThread.sleep(100)\n")
        self.assertEqual([], self.tree.problems())
        self.assertEqual(1, self.tree.run("--base-ref", base))
        self.assertIn("entry added since", self.tree.errors)
        self.assertIn("(1x), replace the wait instead: " + f"{TEST_FILE}\tsleep\tThread.sleep(100)", self.tree.errors)
        self.assertIn("(1x), replace the wait instead: " + f"{TEST_FILE}\tsleep\tThread.sleep(2)", self.tree.errors)

    def test_a_baseline_that_only_lost_lines_passes_against_the_base_and_stale_lines_still_fail(self):
        self.tree.source(TEST_FILE, "Thread.sleep(2)\nThread.sleep(3)\n")
        self.tree.baseline(f"{TEST_FILE}\tsleep\tThread.sleep(2)\n{TEST_FILE}\tsleep\tThread.sleep(3)\n")
        base = self.tree.commit()
        self.tree.source(TEST_FILE, "Thread.sleep(2)\n")
        self.assertEqual(1, self.tree.run("--base-ref", base))
        self.assertIn("stale entry", self.tree.errors)
        self.tree.baseline(f"{TEST_FILE}\tsleep\tThread.sleep(2)\n")
        self.assertEqual(0, self.tree.run("--base-ref", base), self.tree.errors)

    def test_a_base_without_a_baseline_checks_only_the_tree(self):
        self.tree.source(TEST_FILE, "fun example() = Unit\n")
        (self.tree.root / ".github/scripts" / checker.BASELINE_NAME).unlink()
        base = self.tree.commit()
        self.tree.source(TEST_FILE, "Thread.sleep(2)\n")
        self.tree.baseline(f"{TEST_FILE}\tsleep\tThread.sleep(2)\n")
        self.assertEqual(0, self.tree.run("--base-ref", base), self.tree.errors)
        self.assertIn("has no", self.tree.errors)

    def test_a_base_that_cannot_be_read_stops_the_check(self):
        self.tree.commit()
        with self.assertRaises(SystemExit):
            self.tree.run("--base-ref", "no-such-ref")

    def test_a_malformed_baseline_line_stops_the_check(self):
        self.tree.baseline("not a baseline line\n")
        with self.assertRaises(SystemExit):
            self.tree.problems()


if __name__ == "__main__":
    unittest.main()

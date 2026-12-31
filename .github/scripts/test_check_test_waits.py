"""Tests of check_test_waits.py. Run with: python3 -m unittest discover -s .github/scripts -p 'test_*.py'"""

import contextlib
import io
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

    def run(self):
        with contextlib.redirect_stderr(io.StringIO()):
            return checker.main(["--root", str(self.root)])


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
            "gate.await()",
            "gate.pass(10.seconds)",
        ]) + "\n")
        self.assertEqual([], self.tree.problems())

    def test_waits_in_comments_and_other_source_sets_pass(self):
        self.tree.source(TEST_FILE, "// Thread.sleep(5) would race here.\n/** privateField(\"x\") */\n * Thread.onSpinWait()\n")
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

    def test_a_malformed_baseline_line_stops_the_check(self):
        self.tree.baseline("not a baseline line\n")
        with self.assertRaises(SystemExit):
            self.tree.problems()


if __name__ == "__main__":
    unittest.main()

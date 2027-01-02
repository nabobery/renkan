"""Tests of check_test_waits.py. Run with: python3 -m unittest discover -s .github/scripts -p 'test_*.py'"""

import contextlib
import io
import json
import os
import subprocess
import tempfile
import unittest
from collections import Counter
from pathlib import Path

import check_test_waits as checker

REPOSITORY = Path(__file__).resolve().parents[2]


class Tree:
    """A repository with test sources and a baseline of its own, in [directory]/tree, with room beside it for files it does not hold."""

    def __init__(self, directory):
        self.directory = Path(directory)
        self.root = self.directory / "tree"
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

    def git(self, *arguments):
        command = ["git", "-C", str(self.root), "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "-c", "commit.gpgsign=false"]
        return subprocess.run([*command, *arguments], check=True, capture_output=True, text=True).stdout.strip()

    def commit(self):
        """Commits the tree as it is and returns the commit."""
        if not (self.root / ".git").exists():
            self.git("init", "-q", "-b", "main")
        self.git("add", "-A")
        self.git("commit", "-q", "--allow-empty", "-m", "state")
        return self.git("rev-parse", "HEAD")

    def run_for_event(self, name, event):
        """Runs the check as CI does for a GitHub Actions event [name] whose payload is [event]."""
        payload = self.directory / "event.json"
        payload.write_text(json.dumps(event), encoding="utf-8")
        saved = {key: os.environ.get(key) for key in ("GITHUB_EVENT_NAME", "GITHUB_EVENT_PATH")}
        os.environ.update(GITHUB_EVENT_NAME=name, GITHUB_EVENT_PATH=str(payload))
        try:
            return self.run("--github-event")
        finally:
            for key, value in saved.items():
                if value is None:
                    os.environ.pop(key, None)
                else:
                    os.environ[key] = value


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
            ("timed-await", "val worker = thread { release.await(10, TimeUnit.SECONDS) }"),
            ("timed-await", "val job = scope.launch { release.await(10, TimeUnit.SECONDS) }"),
            ("timed-await", "val worker = Thread { release.await(10, TimeUnit.SECONDS) }"),
            ("timed-await", "check(scope.launch(Dispatchers.IO) { release.await(10, TimeUnit.SECONDS) }.isActive)"),
            ("timed-await", "val failure = runCatching { latch.await(10, TimeUnit.SECONDS) }.exceptionOrNull()"),
            ("timed-await", "runCatching { latch.await(10, TimeUnit.SECONDS) }.onFailure { println(it) }"),
            ("timed-await", "assertTrue(runCatching { latch.await(10, TimeUnit.SECONDS) }.isSuccess)"),
            ("timed-await", "(latch.await(1, TimeUnit.SECONDS))"),
            ("timed-await", "check((runCatching {\n        latch.await(1, TimeUnit.SECONDS)\n    }).isSuccess)"),
            ("timed-await", "scope.launch(Dispatchers.IO, { latch.await(1, TimeUnit.SECONDS) })"),
            ("sleep", "val label = \"${'{'}\"; Thread.sleep(1)"),
            ("sleep", "val label = \"${ /* { */ 1 }\"; Thread.sleep(1)"),
            ("timed-await", "thread { ((latch.await(1, TimeUnit.SECONDS))) }"),
            ("timed-await", "if (enabled) latch.await(1, TimeUnit.SECONDS) else false"),
            ("timed-await", "if (enabled) { latch.await(1, TimeUnit.SECONDS) } else false"),
            ("timed-await", "if (enabled) false else (latch.await(1, TimeUnit.SECONDS))"),
            ("timed-await", "when (mode) {\n        1 -> latch.await(1, TimeUnit.SECONDS)\n        else -> false\n    }"),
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
            "val ok = latch?.await(1, TimeUnit.SECONDS)",
            "assertTrue(holder!!.latch!!.await(1, TimeUnit.SECONDS))",
            "val ok = withLock { latch.await(1, TimeUnit.SECONDS) }",
            "assertEquals(true, runCatching { latch.await(1, TimeUnit.SECONDS) }.getOrNull())",
            "val opened = runCatching { latch.await(1, TimeUnit.SECONDS) }.getOrElse { false }",
            "fun opened(): Boolean = runBlocking { latch.await(1, TimeUnit.SECONDS) }",
            "fun opened() = runBlocking { latch.await(1, TimeUnit.SECONDS) }",
            "check((latch.await(1, TimeUnit.SECONDS)))",
            "check(withContext(Dispatchers.IO, {\n    latch.await(1, TimeUnit.SECONDS)\n}))",
            "check(run<Boolean> { latch.await(1, TimeUnit.SECONDS) })",
            "when {\n    latch.await(1, TimeUnit.SECONDS) -> println(1)\n    else -> error(\"timeout\")\n}",
            "val ok = (latch.await(1, TimeUnit.SECONDS))",
            "assertTrue(!(latch.await(1, TimeUnit.SECONDS)))",
            "check(if (enabled) latch.await(1, TimeUnit.SECONDS) else true)",
            "check(if (enabled) true else latch.await(1, TimeUnit.SECONDS))",
            "check(if (enabled) { latch.await(1, TimeUnit.SECONDS) } else true)",
            "check(if (a) true else if (b) latch.await(1, TimeUnit.SECONDS) else false)",
            "val ok = when (mode) {\n    1 -> latch.await(1, TimeUnit.SECONDS)\n    else -> false\n}",
            "check(when {\n    enabled -> { latch.await(1, TimeUnit.SECONDS) }\n    else -> true\n})",
            "val barrier = CyclicBarrier(2)",
            "barrier.await(10, java.util.concurrent.TimeUnit.SECONDS)",
            "gate.await()",
            "gate.pass(10.seconds)",
        ]) + "\n")
        self.assertEqual([], self.tree.problems())

    def test_a_function_that_drops_its_body_drops_the_await(self):
        self.tree.source(TEST_FILE, "\n".join([
            "fun declaredUnit(): Unit = runBlocking { latch.await(10, TimeUnit.SECONDS) }",
            "",
            "@Test",
            "fun aTest() = runBlocking {",
            "    started.countDown()",
            "    latch.await(10, TimeUnit.SECONDS)",
            "}",
            "",
            "fun kept(): Boolean = runBlocking { latch.await(1, TimeUnit.SECONDS) }",
        ]) + "\n")
        kinds = Counter(code for _, kind, code in checker.occurrences(self.tree.root) if kind == "timed-await")
        self.assertEqual(Counter({
            "fun declaredUnit(): Unit = runBlocking { latch.await(10, TimeUnit.SECONDS) }": 1,
            "latch.await(10, TimeUnit.SECONDS)": 1,
        }), kinds)

    def test_a_barrier_is_exempt_only_where_its_declaration_reaches(self):
        self.tree.source(TEST_FILE, "\n".join([
            "class Example(private val shared: CyclicBarrier) {",
            "    fun barrier() {",
            "        val gate = CyclicBarrier(2)",
            "        gate.await(10, TimeUnit.SECONDS)",
            "        shared.await(1, TimeUnit.SECONDS)",
            "    }",
            "",
            "    fun parameter(other: CyclicBarrier) {",
            "        other.await(1, TimeUnit.SECONDS)",
            "    }",
            "",
            "    fun latch() {",
            "        val gate = CountDownLatch(1)",
            "        gate.await(10, TimeUnit.SECONDS)",
            "        val other = CountDownLatch(1)",
            "        other.await(1, TimeUnit.SECONDS)",
            "    }",
            "}",
        ]) + "\n")
        problems = self.tree.problems()
        self.assertEqual(
            [f"{TEST_FILE}: new timed-await wait (1x): gate.await(10, TimeUnit.SECONDS)",
             f"{TEST_FILE}: new timed-await wait (1x): other.await(1, TimeUnit.SECONDS)"],
            problems,
        )

    def test_a_barrier_exempts_only_a_bare_receiver_its_nearest_declaration_names(self):
        self.tree.source(TEST_FILE, "\n".join([
            "class Fixture(val gate: CyclicBarrier) {",
            "    fun waitFor(gate: CountDownLatch) {",
            "        gate.await(1, TimeUnit.SECONDS)",
            "    }",
            "",
            "    fun member() {",
            "        this.gate.await(1, TimeUnit.SECONDS)",
            "        gate.await(1, TimeUnit.SECONDS)",
            "    }",
            "",
            "    fun other(other: Holder) {",
            "        val gate = CyclicBarrier(2)",
            "        gate.await(1, TimeUnit.SECONDS)",
            "        other.gate.await(2, TimeUnit.SECONDS)",
            "    }",
            "}",
        ]) + "\n")
        kinds = Counter(code for _, kind, code in checker.occurrences(self.tree.root) if kind == "timed-await")
        self.assertEqual(Counter({"gate.await(1, TimeUnit.SECONDS)": 1, "other.gate.await(2, TimeUnit.SECONDS)": 1}), kinds)

    def test_this_names_a_member_whatever_a_local_of_the_same_name_is(self):
        self.tree.source(TEST_FILE, "\n".join([
            "class Latched {",
            "    val gate = CountDownLatch(1)",
            "    fun f() {",
            "        val gate = CyclicBarrier(2)",
            "        this.gate.await(1, TimeUnit.SECONDS)",
            "        gate.await(3, TimeUnit.SECONDS)",
            "    }",
            "}",
            "",
            "class Barred(private val gate: CyclicBarrier) {",
            "    fun f() {",
            "        val gate = CountDownLatch(1)",
            "        this.gate.await(2, TimeUnit.SECONDS)",
            "        gate.await(4, TimeUnit.SECONDS)",
            "    }",
            "}",
        ]) + "\n")
        kinds = Counter(code for _, kind, code in checker.occurrences(self.tree.root) if kind == "timed-await")
        self.assertEqual(Counter({"this.gate.await(1, TimeUnit.SECONDS)": 1, "gate.await(4, TimeUnit.SECONDS)": 1}), kinds)

    def test_a_member_barrier_is_seen_above_its_declaration(self):
        self.tree.source(TEST_FILE, "\n".join([
            "class Barred {",
            "    fun f() { gate.await(1, TimeUnit.SECONDS) }",
            "    val gate = CyclicBarrier(2)",
            "}",
            "",
            "fun g() {",
            "    other.await(2, TimeUnit.SECONDS)",
            "    val other = CyclicBarrier(2)",
            "}",
        ]) + "\n")
        kinds = Counter(code for _, kind, code in checker.occurrences(self.tree.root) if kind == "timed-await")
        self.assertEqual(Counter({"other.await(2, TimeUnit.SECONDS)": 1}), kinds)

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

    def test_a_pull_request_is_compared_with_its_merge_commits_first_parent(self):
        self.tree.commit()
        self.assertEqual("HEAD^1", checker.base_ref_for_event(self.tree.root, "pull_request", {}))

    def test_a_push_is_compared_with_the_commit_before_it_not_only_its_parent(self):
        self.tree.source(TEST_FILE, "fun example() = Unit\n")
        before = self.tree.commit()
        self.tree.source(TEST_FILE, "Thread.sleep(100)\n")
        self.tree.baseline(f"{TEST_FILE}\tsleep\tThread.sleep(100)\n")
        self.tree.commit()
        self.tree.source(TEST_FILE, "Thread.sleep(100)\n// A later commit of the same push.\n")
        self.tree.commit()
        event = {"before": before, "repository": {"default_branch": "main"}}
        self.assertEqual(before, checker.base_ref_for_event(self.tree.root, "push", event))
        self.assertEqual(1, self.tree.run_for_event("push", event))
        self.assertIn("entry added since " + before, self.tree.errors)
        self.assertEqual(0, self.tree.run("--base-ref", "HEAD^1"), "the parent alone misses the earlier commit")

    def test_a_push_whose_commit_before_cannot_be_read_is_compared_with_where_it_left_the_default_branch(self):
        self.tree.source(TEST_FILE, "fun example() = Unit\n")
        fork = self.tree.commit()
        self.tree.git("update-ref", "refs/remotes/origin/main", fork)
        self.tree.git("checkout", "-q", "-b", "topic")
        self.tree.source(TEST_FILE, "Thread.sleep(100)\n")
        self.tree.baseline(f"{TEST_FILE}\tsleep\tThread.sleep(100)\n")
        self.tree.commit()
        for before in ["0" * 40, "1" * 40, None]:
            with self.subTest(before=before):
                event = {"before": before, "repository": {"default_branch": "main"}}
                self.assertEqual(fork, checker.base_ref_for_event(self.tree.root, "push", event))
                self.assertEqual(1, self.tree.run_for_event("push", event))
                self.assertIn("entry added since " + fork, self.tree.errors)

    def test_a_push_on_the_default_branch_whose_commit_before_cannot_be_read_fails(self):
        self.tree.source(TEST_FILE, "fun example() = Unit\n")
        head = self.tree.commit()
        self.tree.git("update-ref", "refs/remotes/origin/main", head)
        for before in ["0" * 40, "1" * 40]:
            with self.subTest(before=before):
                with self.assertRaises(SystemExit):
                    checker.base_ref_for_event(self.tree.root, "push", {"before": before, "repository": {"default_branch": "main"}})

    def test_a_merge_group_is_compared_with_the_branch_it_merges_into(self):
        self.tree.source(TEST_FILE, "fun example() = Unit\n")
        base = self.tree.commit()
        self.tree.source(TEST_FILE, "Thread.sleep(100)\n")
        self.tree.baseline(f"{TEST_FILE}\tsleep\tThread.sleep(100)\n")
        self.tree.commit()
        self.tree.source(TEST_FILE, "Thread.sleep(100)\n// The next pull request in the queue.\n")
        self.tree.commit()
        event = {"merge_group": {"base_sha": base, "head_sha": "unused"}}
        self.assertEqual(base, checker.base_ref_for_event(self.tree.root, "merge_group", event))
        self.assertEqual(1, self.tree.run_for_event("merge_group", event))
        self.assertIn("entry added since " + base, self.tree.errors)

    def test_a_merge_group_whose_base_cannot_be_read_fails(self):
        self.tree.commit()
        for event in [{}, {"merge_group": {}}, {"merge_group": {"base_sha": "1" * 40}}]:
            with self.subTest(event=event):
                with self.assertRaises(SystemExit):
                    checker.base_ref_for_event(self.tree.root, "merge_group", event)

    def test_other_events_have_no_base_and_fail(self):
        self.tree.commit()
        with self.assertRaises(SystemExit):
            checker.base_ref_for_event(self.tree.root, "workflow_dispatch", {})

    def test_a_malformed_baseline_line_stops_the_check(self):
        self.tree.baseline("not a baseline line\n")
        with self.assertRaises(SystemExit):
            self.tree.problems()


if __name__ == "__main__":
    unittest.main()

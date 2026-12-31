import contextlib
import io
import json
import unittest

from rerun_unstarted import main, rerun


def job(name: str, conclusion: str, started: bool = True) -> dict:
    if started:
        return {"name": name, "conclusion": conclusion, "steps": [{"name": "Set up job"}], "runner_id": 7}
    return {"name": name, "conclusion": conclusion, "steps": [], "runner_id": 0}


class RerunUnstartedTest(unittest.TestCase):
    def test_a_started_failure_beside_an_unstarted_required_checks_is_not_rerun(self):
        jobs = [job("build", "success"), job("windows / JVM tests (1 of 2)", "failure"),
                job("Required checks", "cancelled", started=False)]
        self.assertFalse(rerun(jobs))

    def test_an_ordinary_test_failure_is_not_rerun(self):
        jobs = [job("build", "failure"), job("Required checks", "failure")]
        self.assertFalse(rerun(jobs))

    def test_a_job_no_runner_picked_up_is_rerun(self):
        jobs = [job("build", "success"), job("apple / iOS", "cancelled", started=False),
                job("Required checks", "failure")]
        self.assertTrue(rerun(jobs))

    def test_an_unstarted_required_checks_alone_is_rerun(self):
        jobs = [job("build", "success"), job("Required checks", "cancelled", started=False)]
        self.assertTrue(rerun(jobs))

    def test_an_unstarted_job_beside_a_started_failure_is_not_rerun(self):
        jobs = [job("build", "failure"), job("apple / iOS", "cancelled", started=False),
                job("Required checks", "failure")]
        self.assertFalse(rerun(jobs))

    def test_a_job_cancelled_after_it_started_is_not_rerun(self):
        jobs = [job("apple / iOS", "cancelled"), job("Required checks", "failure")]
        self.assertFalse(rerun(jobs))

    def test_a_job_whose_steps_are_missing_is_not_taken_as_unstarted(self):
        for steps in [None, "missing"]:
            with self.subTest(steps=steps):
                unknown = {"name": "apple / iOS", "conclusion": "cancelled", "runner_id": 0}
                if steps is None:
                    unknown["steps"] = None
                self.assertFalse(rerun([unknown, job("Required checks", "failure")]))

    def test_a_run_whose_jobs_all_passed_is_not_rerun(self):
        jobs = [job("build", "success"), job("windows / desktop", "skipped"), job("Required checks", "success")]
        self.assertFalse(rerun(jobs))


class RerunUnstartedInputTest(unittest.TestCase):
    def decide(self, text: str) -> tuple[int, str]:
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            status = main(io.StringIO(text))
        return status, output.getvalue()

    def test_a_whole_job_list_prints_the_decision(self):
        lines = "".join(json.dumps(each) + "\n" for each in [job("apple / iOS", "cancelled", started=False)])
        self.assertEqual((0, "rerun=true\n"), self.decide(lines))

    def test_an_empty_job_list_fails_without_a_decision(self):
        self.assertEqual((1, ""), self.decide(""))

    def test_a_job_list_cut_off_in_a_line_fails_without_a_decision(self):
        whole = json.dumps(job("apple / iOS", "cancelled", started=False))
        cut = json.dumps(job("build", "failure"))[:20]
        self.assertEqual((1, ""), self.decide(f"{whole}\n{cut}"))


if __name__ == "__main__":
    unittest.main()

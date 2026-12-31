---
id: tests
name: Test evidence and determinism
paths:
  - "shared/src/*Test/**"
---

Ask what defect each changed test would catch. Report a test that still passes
when the behavior it names is removed, and name the assertion that is missing. A
fake such as `FakeImaging` or `FakeReader` can hide a platform difference, so
check that its behavior matches the real implementation.

Apply rule 2 of `AGENTS.md` and `.agents/skills/renkan-concurrency-tests/SKILL.md`,
which say how a test may wait and how to order barriers.
Report an added fixed wait, with `delay(...)` or `Thread.sleep(...)`, that a
positive assertion depends on, and a polling loop without a deadline. A fixed wait
passes only when the machine is fast enough. Suggest the state or barrier the test
could wait on instead.

Host tests do not exercise `BitmapRegionDecoder`, so a passing suite is no evidence
for `AndroidPageImaging`.

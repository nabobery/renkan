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

`AGENTS.md` asks tests to wait on explicit signals. Report only the violations
described below. These forms of waiting are acceptable:

- waiting for a `StateFlow` value, a barrier or a returned job;
- polling a condition until a deadline, such as `awaitAttempts` in
  `ReaderSessionTest.kt`, when the object exposes no signal to wait on;
- a short `delay(...)` before asserting that something did not happen.

Report an added fixed wait, with `delay(...)` or `Thread.sleep(...)`, that a
positive assertion depends on, and a polling loop without a deadline. A fixed wait
passes only when the machine is fast enough. Suggest the state or barrier the test
could wait on instead.

Host tests do not exercise `BitmapRegionDecoder`, so a passing suite is no evidence
for `AndroidPageImaging`.

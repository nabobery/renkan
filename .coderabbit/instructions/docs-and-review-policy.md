---
id: docs-and-review-policy
name: Docs, ADRs and review policy
paths:
  - "**/*.md"
  - ".coderabbit.yaml"
  - "shared/src/*Main/**"
  - "androidApp/**"
  - "desktopApp/**"
  - "iosApp/**"
---

Check each changed command, path, symbol, limit and key binding against the
current code. Report the ones that are wrong. Leave wording and tone alone.

`docs/building.md` describes what the app does for the person using it. When a
pull request changes that behavior, check that the matching paragraph changed.

An accepted ADR keeps its decision. A pull request that changes the decision adds
a new ADR that supersedes the old one, and lists it in `docs/adr/README.md`.
Correcting a path or a typo in an accepted ADR is fine.

The README lists planned features and says so. A feature that does not exist yet
is not a defect there.

For files under `.coderabbit/`, CI checks that the paths and symbols they name still
exist. Check that what the body says about them is true, and that `paths` covers the
files the body asks to review. A document whose `paths` miss a file is never applied
to a change in that file.

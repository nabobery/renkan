---
id: pinned-build-inputs
name: Pinned build inputs
paths:
  - "gradle/**"
  - "**/*.gradle.kts"
  - ".github/**"
mode: warning
report: platform
---

Fail if the pull request does any of these:

- adds or changes a library or plugin version to a range, `+`, `latest.release` or
  a `SNAPSHOT`;
- declares an external library or plugin version in a build script instead of
  `gradle/libs.versions.toml`;
- adds a repository to `settings.gradle.kts`, or removes
  `RepositoriesMode.FAIL_ON_PROJECT_REPOS`, without a reason in the pull request
  description;
- changes `distributionUrl` in `gradle/wrapper/gradle-wrapper.properties` without
  changing `distributionSha256Sum`, removes the checksum, or turns off
  `validateDistributionUrl`;
- references a third-party or `actions/*` action by a tag or branch instead of a
  full commit SHA;
- leaves a new or changed workflow without explicit `permissions`, with wider
  `permissions` than before, with an `actions/checkout` step that lacks
  `persist-credentials: false`, or with a `gradle/actions/setup-gradle` step that
  lacks `validate-wrappers: true`, without a reason in the pull request
  description.

Name the file and the value in the result. Pass if none of these applies.

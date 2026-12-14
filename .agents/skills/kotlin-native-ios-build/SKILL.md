---
name: kotlin-native-ios-build
description: Diagnose and speed up slow Kotlin/Native iOS simulator tests, static framework linking, and Xcode builds in Renkan.
disable-model-invocation: true
---

# Kotlin/Native iOS build performance

Turn a slow iOS build or simulator test run into a measured diagnosis and a safe fix without changing release behavior.

## Measure first

1. Classify the slow command: local Gradle test (`:shared:iosSimulatorArm64Test`), Xcode build phase (`embedAndSignAppleFrameworkForXcode`), or GitHub Actions (`apple.yml`).
2. Run the exact command twice when possible. The first run downloads the Kotlin/Native toolchain into `~/.konan` and warms caches; only the second run measures incremental speed.
3. Capture per-task timings with `-Pkotlin.build.report.output=file` (writes under `build/reports/kotlin-build/`) or `--profile`.

## Target-specific checks in Renkan

| Symptom | Check in Renkan | Fix |
| --- | --- | --- |
| Slow simulator test boot | Default simulator lookup starts an unintended device | Pass `-Prenkan.iosSimulator=<UDID>` from `xcrun simctl list devices available` |
| Unnecessary architecture linking locally | Building both `iosArm64` and `iosSimulatorArm64` during simulator work | Run `:shared:compileTestKotlinIosSimulatorArm64` or `:shared:iosSimulatorArm64Test` directly instead of broad `build` or `allTests` |
| Repeated toolchain downloads in CI | `.github/workflows/apple.yml` missing `~/.konan` cache | Cache `~/.konan` keyed on Kotlin version in `gradle/libs.versions.toml` |
| Long Gradle configuration pause | Configuration cache misses across runs | Keep `gradle.properties` configuration cache compatible and avoid varying Gradle properties per run |
| Xcode build phase uses wrong JDK | The `project.pbxproj` shell phase runs `./gradlew :shared:embedAndSignAppleFrameworkForXcode`, and Gradle resolves `JAVA_HOME` or `java` from `PATH` | Set `JAVA_HOME` to vendor JDK 21 before running `xcodebuild` |
| Parallel native links starve RAM | Multiple `link*` tasks running concurrently | Limit workers with `--max-workers=2` when linking multiple frameworks |

## Guardrails

- Keep `isStatic = true` and `baseName = "Shared"` in `shared/build.gradle.kts` unless Xcode linkage changes together.
- Verify unsigned simulator builds still succeed without signing credentials:

```sh
xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug \
  -destination 'generic/platform=iOS Simulator' -derivedDataPath iosApp/build \
  CODE_SIGNING_ALLOWED=NO build
```

- Report measured before and after wall-clock times with the exact command, build state (clean or warm), and host hardware.

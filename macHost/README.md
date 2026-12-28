# macOS XPC confinement probe

Keep macOS extension execution off. The native check passed on macOS 26.5.2 arm64, but cleanup failed and the packaged JVM has only been built. This experiment loads no extensions and has no connection to the desktop app.

Run `python3 macHost/run.py` to print the recorded results. It reads [measurement.json](measurement.json) without launching the service. The Team ID column distinguishes local experiments from checks that require release signing. An unverified row is a gap, including controls that have no implementation yet.

## What ran

The parent read a random marker in a private directory under the user's home. It kept the file open while it contacted the nested service by identifier and required the signed service's CDHash on the connection. The service checked the parent's identifier. Ad-hoc identifiers alone do not establish publisher identity.

The service's open of the same path returned EPERM. The parent matched the reply PID to the XPC peer, measured sandbox status 0 for itself and 1 for the service, and read code signing flags 0x22011311 for the live service. That includes [CS_RUNTIME](https://github.com/apple-oss-distributions/xnu/blob/main/osfmk/kern/cs_blobs.h). The probe uses sandbox_check and csops for local diagnostics only. The DB canary was a file containing random text.

The PID exited. Unregistration returned -10814 and a separate LaunchServices check found no registration. The canary, build and empty Application Scripts directory were removed. macOS denied deletion of the worker container's metadata. The container remains. No further live tests ran. That failure says nothing about whether a second source can read a first source's data.

## Separate build check

With JAVA_HOME set to an arm64 JDK 21 home, run `python3 macHost/run.py --build-only`. The runner also accepts `--jdk`. It builds in a temporary directory under `macHost/build`, signs from the inside out, displays each signature's entitlements, verifies the bundle and removes the build. The Temurin 21.0.13.1 build used 45,583,070 bytes.

| Ad-hoc binary with hardened runtime | Entitlements read back |
| --- | --- |
| Parent | None |
| XPC service | Only `com.apple.security.app-sandbox` |
| Runtime helper `jspawnhelper` | None |
| Runtime libraries `libjava.dylib`, `libjimage.dylib`, `libjli.dylib`, `libjsig.dylib`, `libnet.dylib`, `libnio.dylib`, `libosxsecurity.dylib`, `libsyslookup.dylib`, `libverify.dylib` and `libzip.dylib` | None |
| Server libraries `server/libjsig.dylib` and `server/libjvm.dylib` | None |

No binary requests a JIT, unsigned executable memory or library validation exception. The build cannot establish whether these settings let the JVM start. Check [library validation](https://developer.apple.com/documentation/bundleresources/entitlements/com.apple.security.cs.disable-library-validation) with a Team ID before drawing shipping conclusions.

## Live modes

Use only on a disposable Mac where the test container can be discarded. Stop on any macOS permission prompt. Do not grant access or change security settings. [Apple documents protection of app containers](https://developer.apple.com/documentation/xcode/protecting-local-app-data-using-containers).

- `--native` runs the home file and live process checks.
- `--jvm` runs the same checks with the packaged service. Only after those checks succeed does the parent return the service's one-use challenge. The service measures time from dlopen through JNI_CreateJavaVM, then calls Probe.run to verify java.home and the runtime module list. The challenge is per connection and the admission flag is per process. Relaunch and second-client behavior remain untested.

Neither mode proves isolation across runs. Neither touches the clipboard or Keychain. A zero exit from a selected mode covers only that mode's checks.

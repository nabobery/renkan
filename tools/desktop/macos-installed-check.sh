#!/usr/bin/env bash
# Installs Renkan from a DMG into a scratch Applications folder, opens it on a new library and on the frozen
# version 23 library, replaces it with a later version and checks that the library is unchanged. Local release check
# for macOS; it needs a logged-in desktop session and runs no hosted job.
#
#   tools/desktop/macos-installed-check.sh
#
# Everything it writes goes to build/macos-installed-check/, which it empties first. The app runs with user.home set to
# a scratch home there, so it never opens the real library.
#
# Environment:
#   RENKAN_GRADLE           The command that runs Gradle, split on spaces. Defaults to tools/gradle.sh in this checkout.
#   RENKAN_LIBRARY_CHECKER  The library checker. Defaults to .github/scripts/check_library_upgrade.py.
#   RENKAN_UPGRADE_FIXTURE  A version 23 library to use instead of writing one with :shared:writeLibraryUpgradeFixture.
set -euo pipefail

# The physical path, as lsof reports the files the app maps, even when the checkout is reached through a link.
root=$(cd "$(dirname "$0")/../.." && pwd -P)
cd "$root"
work=$root/build/macos-installed-check
first_version=1.0.0
upgrade_version=1.0.1
if [ -n "${RENKAN_GRADLE:-}" ]; then read -r -a gradle <<<"$RENKAN_GRADLE"; else gradle=("$root/tools/gradle.sh"); fi
checker=${RENKAN_LIBRARY_CHECKER:-$root/.github/scripts/check_library_upgrade.py}
helper=$root/tools/desktop/macos_installed_check.py
dmg_dir=$root/desktopApp/build/compose/binaries/main/dmg

home=$work/home
apps=$work/Applications
app=$apps/Renkan.app
data="$home/Library/Application Support/Renkan"
mountpoint=$work/mount
real_data="$HOME/Library/Application Support/Renkan"
pid=
mounted=
real_listed=
real_checked=

# Writes $* to stderr, which goes to the log, or to the stderr the script started with once the log's pipe is gone.
# Never fails, so that the cleanup goes on whatever happened to the log. It runs /bin/echo, because Bash's own echo
# keeps what it failed to write and writes it again with its next output, including into a command substitution.
say() { /bin/echo "$*" >&2 2>/dev/null || /bin/echo "$*" >&9 2>/dev/null || true; }

fail() {
    say "FAILED: $*"
    exit 1
}

step() { printf '\n== %s\n' "$*"; }

# Compares the real library folder with the manifest taken before the run. Returns 1 and shows the difference when it
# changed, and 2 when it could not be read.
compare_real() {
    python3 "$helper" manifest "$real_data" >"$work/real-after.txt" || { say "Could not list $real_data after the run"; return 2; }
    if ! cmp -s "$work/real-before.txt" "$work/real-after.txt"; then
        say "The real library folder at $real_data changed during the run:"
        diff "$work/real-before.txt" "$work/real-after.txt" | head -n 40 >&2 2>/dev/null
        return 1
    fi
    if grep -qx absent "$work/real-before.txt"; then
        say "The real library folder at $real_data was absent before the run and still is"
    else
        say "The real library folder at $real_data lists the same entries, modes, sizes, modification times and contents as before the run"
    fi
    return 0
}

# Stops the app, detaches the DMG and compares the real library folder, logging only through say, so that a log
# whose pipe broke cannot stop it.
cleanup() {
    local status=$?
    set +e
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
        kill -9 "$pid" 2>/dev/null
        say "Stopped Renkan ($pid), which was still running"
    fi
    if [ -n "$mounted" ]; then
        hdiutil detach -quiet "$mountpoint" 2>/dev/null || hdiutil detach -force -quiet "$mountpoint" 2>/dev/null || say "Could not detach $mountpoint"
    fi
    if [ -n "$real_listed" ] && [ -z "$real_checked" ]; then
        local real=0
        compare_real || real=$?
        case "$real" in
            0) ;;
            1) say "FAILED, separately from the failure above: the real library folder changed" ;;
            *) say "FAILED, separately from the failure above: could not check the real library folder" ;;
        esac
    fi
    exit "$status"
}
trap cleanup EXIT

[ "$(uname -s)" = Darwin ] || fail "This check runs on macOS"
[ -f "$checker" ] || fail "No library checker at $checker. It comes with the Windows upgrade check; set RENKAN_LIBRARY_CHECKER to a copy of it."

# The JVM's option parser splits JAVA_TOOL_OPTIONS on spaces outside quotes and has no escapes, and the quit event
# names the app inside an AppleScript string.
case "$work" in *[\'\"\\]*) fail "The checkout's path has a quote or backslash, which JAVA_TOOL_OPTIONS and AppleScript cannot carry: $work" ;; esac

check() { python3 "$checker" "$@"; }

rm -rf "$work"
mkdir -p "$work/tmp" "$home" "$apps" "$mountpoint"
# A write to the log after its tee died then fails instead of ending the script before its cleanup, and fd 9 keeps the
# stderr the script started with for the cleanup's messages.
trap : PIPE
exec 9>&2
exec > >(tee "$work/run.log") 2>&1
# Everything under the real library folder, which nothing here may change, or that it is absent.
python3 "$helper" manifest "$real_data" >"$work/real-before.txt" || fail "Could not list the real library folder at $real_data"
real_listed=1

# Packages the DMG for version $1, with any further Gradle arguments, and copies it to $work/$2.dmg.
package() {
    local version=$1 name=$2
    shift 2
    rm -rf "$dmg_dir"
    "${gradle[@]}" "-Prenkan.packageVersion=$version" "$@" :desktopApp:packageDmg || fail "Packaging $version failed"
    local dmgs=("$dmg_dir"/*.dmg)
    [ "${#dmgs[@]}" -eq 1 ] && [ -f "${dmgs[0]}" ] || fail "Packaging $version left ${#dmgs[@]} DMGs: ${dmgs[*]}"
    cp "${dmgs[0]}" "$work/$name.dmg"
}

# Fails unless the library at $work/library-v23.db is the frozen version 23 library, before any app opens it.
check_seed() {
    [ -f "$work/library-v23.db" ] || fail "No version 23 library was written"
    check snapshot "$work/library-v23.db" "$work/seed.json" || fail "Could not read $work/library-v23.db"
    check seed "$work/seed.json" || fail "$work/library-v23.db is not the frozen version 23 library"
}

step "Packaging $first_version and $upgrade_version from the same commit"
if [ -n "${RENKAN_UPGRADE_FIXTURE:-}" ]; then
    cp "$RENKAN_UPGRADE_FIXTURE" "$work/library-v23.db"
    check_seed
    package "$first_version" first
else
    package "$first_version" first "-Prenkan.upgradeFixture=$work/library-v23.db" :shared:writeLibraryUpgradeFixture
    check_seed
fi
package "$upgrade_version" upgrade

# Fails unless the app at $1 is version $2, built for this Mac, ad-hoc signed, sound, and carries its own Java runtime.
check_app() {
    local bundle=$1 version=$2 plist=$1/Contents/Info.plist
    local found
    found=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$plist")
    [ "$found" = "$version" ] || fail "$bundle is version $found, not $version"
    found=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$plist")
    [ "$found" = app.renkan ] || fail "$bundle has bundle ID $found"
    found=$(lipo -archs "$bundle/Contents/MacOS/Renkan")
    [ "$found" = "$(uname -m)" ] || fail "The launcher is built for $found, not $(uname -m)"
    [ -f "$bundle/Contents/runtime/Contents/Home/lib/server/libjvm.dylib" ] || fail "$bundle carries no Java runtime"
    codesign --display --verbose=2 "$bundle" 2>&1 | grep -qx 'Signature=adhoc' || fail "$bundle is not ad-hoc signed"
    codesign --verify --deep --strict "$bundle" || fail "$bundle fails codesign --verify --deep --strict"
    if spctl --assess --type execute "$bundle" 2>/dev/null; then
        echo "Warning: Gatekeeper accepted $bundle, which is not notarized"
    else
        echo "Gatekeeper rejects $bundle, as expected for an app that is not notarized"
    fi
    echo "$bundle: version $version, $(uname -m), ad-hoc signed, with its own Java runtime"
}

# Copies the app from the DMG $1 into the scratch Applications folder in place of any copy there, as a person drags it.
install() {
    local dmg=$1 version=$2
    hdiutil attach -nobrowse -readonly -noautoopen -quiet -mountpoint "$mountpoint" "$dmg"
    mounted=1
    check_app "$mountpoint/Renkan.app" "$version"
    rm -rf "$app"
    ditto "$mountpoint/Renkan.app" "$app"
    hdiutil detach -quiet "$mountpoint"
    mounted=
    check_app "$app" "$version"
}

# The ID and size of the first ordinary window that process $1 shows, or nothing. Reads no window content.
window_of() {
    osascript -l JavaScript - "$1" <<'EOF'
ObjC.import("CoreGraphics");
function run(argv) {
  const list = ObjC.castRefToObject($.CGWindowListCopyWindowInfo($.kCGWindowListOptionOnScreenOnly | $.kCGWindowListExcludeDesktopElements, 0));
  for (let i = 0; i < list.count; i++) {
    const w = ObjC.deepUnwrap(list.objectAtIndex(i));
    if (String(w.kCGWindowOwnerPID) === argv[0] && w.kCGWindowLayer === 0 && w.kCGWindowBounds.Width > 100) {
      return w.kCGWindowNumber + " " + w.kCGWindowBounds.Width + "x" + w.kCGWindowBounds.Height;
    }
  }
  return "";
}
EOF
}

# Sends "activate" or "quit" to the running app with PID $1. It addresses the process, never the app's path: an Apple
# event to a path that Launch Services does not see running starts another copy of the app, with the real home and the
# real library. Prints true when activation was asked for, and the error number of the quit event's reply, 0 for none.
to_process() {
    osascript -l JavaScript - "$1" "$2" <<'EOF'
ObjC.import("AppKit");
function run(argv) {
  const pid = Number(argv[0]);
  if (argv[1] === "activate") {
    const app = $.NSRunningApplication.runningApplicationWithProcessIdentifier(pid);
    return String(!app.isNil() && app.activateWithOptions($.NSApplicationActivateAllWindows));
  }
  // kCoreEventClass, kAEQuitApplication: the event the Quit menu item and the Dock send.
  const target = $.NSAppleEventDescriptor.descriptorWithProcessIdentifier(pid);
  const quit = $.NSAppleEventDescriptor.appleEventWithEventClassEventIDTargetDescriptorReturnIDTransactionID(0x61657674, 0x71756974, target, -1, 0);
  const error = Ref();
  const reply = quit.sendEventWithOptionsTimeoutError(0x3, 30, error);
  if (reply.isNil()) return "send failed " + (error[0] ? error[0].code : "");
  const code = reply.paramDescriptorForKeyword(0x6572726e);
  return code.isNil() ? "0" : String(code.int32Value);
}
EOF
}

# Fails if a copy of the scratch app other than the launched one runs.
expect_only_launched() {
    local others
    others=$(pgrep -f "^$(literal "$app/Contents/MacOS/Renkan")( |\$)" | grep -vx "${pid:-0}" || true)
    [ -z "$others" ] || fail "Another copy of the scratch app runs: $(echo "$others" | tr '\n' ' ')"
}

# The PID of the process that holds a lock on the file $1, or "none". Fails when the helper cannot tell.
holder() { python3 "$helper" holder "$1"; }

# Fails unless the launched app itself holds the lock on $data/$1.
expect_held() {
    local found
    found=$(holder "$data/$1") || fail "Could not check who holds $1"
    [ "$found" = "$pid" ] || fail "$1 is held by ${found/none/no process}, not by Renkan ($pid)"
}

expect_free() {
    local found
    found=$(holder "$data/$1") || fail "Could not check whether $1 is free"
    [ "$found" = none ] || fail "$1 is still held, by process $found, after Renkan quit"
}

# The regular expression that matches exactly the text $1.
literal() { printf '%s' "$1" | sed 's/[][\.*^$+?(){}|]/\\&/g'; }

open_by_app() { lsof -t -p "$pid" -a "$data/library.db" >/dev/null 2>&1; }

# Waits until the app's downloads settle, as OfflineStore.reconcile leaves them after it takes offline/owner.lock.
wait_settled() {
    local label=$1 copy=$work/$1.settling.db deadline=$((SECONDS + 60)) status report="no consistent copy of the library was taken"
    while :; do
        expect_held offline/owner.lock
        expect_held library.lock
        status=0
        python3 "$helper" copy-running "$data/library.db" "$copy" || status=$?
        if [ "$status" = 0 ]; then
            status=0
            report=$(check settled "$copy" "$data") || status=$?
            [ "$status" = 0 ] && break
            [ "$status" = 4 ] || { echo "$report"; fail "Could not check whether the downloads are settled (exit $status)"; }
        elif [ "$status" != 3 ]; then
            fail "Could not copy the running library (exit $status)"
        fi
        [ "$SECONDS" -lt "$deadline" ] || { echo "$report"; fail "Renkan did not settle its downloads within 60 seconds"; }
        sleep 1
    done
    expect_held offline/owner.lock
    expect_held library.lock
    echo "Preliminary, from a copy taken while Renkan runs: $report"
    rm -f "$copy"
}

# Launches the installed app as a person's double-click would, but with the scratch home, and checks that it accepts
# the library, then quits it through its quit handler and checks that it exits with 0 and frees its locks.
launch() {
    local label=$1 window='' deadline status report
    echo "Launching $app ($label)"
    expect_only_launched
    env -i HOME="$home" USER="$USER" LOGNAME="$USER" PATH=/usr/bin:/bin:/usr/sbin:/sbin TMPDIR="$work/tmp/" \
        JAVA_TOOL_OPTIONS="-Duser.home=\"$home\" -Djava.io.tmpdir=\"$work/tmp\"" \
        "$app/Contents/MacOS/Renkan" >"$work/$label.out.log" 2>"$work/$label.err.log" 9>&- &
    pid=$!

    deadline=$((SECONDS + 90))
    while [ -z "$window" ]; do
        kill -0 "$pid" 2>/dev/null || { cat "$work/$label.err.log"; fail "Renkan exited before showing a window"; }
        [ "$SECONDS" -lt "$deadline" ] || fail "Renkan showed no window within 90 seconds"
        sleep 1
        window=$(window_of "$pid")
        # A new window opens on the app's own Space, which is not on screen while another app fills the screen.
        # Activating the app, as a click on its Dock icon does, switches to it.
        [ -n "$window" ] || to_process "$pid" activate >/dev/null 2>&1 || true
    done
    echo "Renkan shows window ${window% *}, ${window#* }"
    expect_only_launched
    if screencapture -x -o -l "${window% *}" "$work/$label.png" 2>/dev/null; then
        echo "Captured the window to $work/$label.png"
    else
        echo "Warning: could not capture the window"
    fi

    local jvm
    jvm=$(lsof -p "$pid" -Fn 2>/dev/null | sed -n 's/^n//p' | grep '/libjvm\.dylib$' | head -n 1)
    case "$jvm" in
        "$app"/Contents/runtime/*) echo "Renkan runs on the Java runtime inside the app" ;;
        *) fail "Renkan runs on a Java runtime outside the app: ${jvm:-none found}" ;;
    esac

    deadline=$((SECONDS + 60))
    local found=none
    while :; do
        kill -0 "$pid" 2>/dev/null || fail "Renkan exited before it opened its downloads"
        if [ -f "$data/offline/owner.lock" ]; then
            found=$(holder "$data/offline/owner.lock") || fail "Could not check who holds offline/owner.lock"
            [ "$found" = "$pid" ] && break
            [ "$found" = none ] || fail "offline/owner.lock is held by process $found, not by Renkan ($pid)"
        fi
        [ "$SECONDS" -lt "$deadline" ] || fail "Renkan did not take offline/owner.lock within 60 seconds of its window showing, so it did not accept the library"
        sleep 1
    done
    expect_held library.lock
    open_by_app || fail "Renkan holds offline/owner.lock but does not have library.db open"
    echo "Renkan accepted the library: it holds library.lock and offline/owner.lock and has library.db open"
    wait_settled "$label"

    kill -0 "$pid" 2>/dev/null || fail "Renkan quit before it was asked to"
    expect_only_launched
    # Renkan's quit handler cancels the system's quit and closes the library before it exits itself, so the event's
    # reply is "User canceled" (-128).
    local reply
    reply=$(to_process "$pid" quit)
    case "$reply" in
        0 | -128) ;;
        *) fail "Could not ask Renkan to quit: $reply" ;;
    esac
    deadline=$((SECONDS + 60))
    while kill -0 "$pid" 2>/dev/null; do
        [ "$SECONDS" -lt "$deadline" ] || fail "Renkan did not quit within 60 seconds of being asked"
        sleep 0.25
    done
    status=0
    wait "$pid" || status=$?
    pid=
    [ "$status" = 0 ] || { cat "$work/$label.err.log"; fail "Renkan quit with exit code $status"; }
    if pgrep -f "^$(literal "$app/Contents/MacOS/Renkan")( |\$)" >/dev/null; then fail "A Renkan process is still running after the app quit"; fi
    [ -f "$data/library.lock" ] || fail "Renkan left no library.lock"
    expect_free library.lock
    expect_free offline/owner.lock
    if lsof "$data/library.db" >/dev/null 2>&1; then fail "library.db is still open after Renkan quit"; fi
    [ ! -e "$data/library.db-journal" ] || fail "Renkan left a rollback journal beside library.db"
    echo "Renkan quit with exit code 0, and library.lock and offline/owner.lock are free"
    # A copy taken while the app ran can hold pages of a transaction that later rolled back, so check the closed file.
    status=0
    report=$(check settled "$data/library.db" "$data") || status=$?
    echo "$report"
    [ "$status" = 0 ] || fail "The library Renkan closed is not settled (exit $status)"
}

snapshot() { check snapshot "$1" "$work/$2.json"; }

step "Recording what was built"
revision=$(git rev-parse HEAD)
[ -z "$(git status --porcelain --untracked-files=no)" ] || revision="$revision with uncommitted changes"
os="macOS $(sw_vers -productVersion) ($(sw_vers -buildVersion)), $(uname -m)"
[ "$(sysctl -n sysctl.proc_translated 2>/dev/null || echo 0)" = 1 ] && os="$os under Rosetta"
# shellcheck source=tools/device/env.sh
jdk=$( (. tools/device/env.sh >/dev/null 2>&1; "$JAVA_HOME/bin/java" -version 2>&1 | head -n 1) )
first_sha=$(shasum -a 256 "$work/first.dmg" | cut -d ' ' -f 1)
upgrade_sha=$(shasum -a 256 "$work/upgrade.dmg" | cut -d ' ' -f 1)
echo "Revision: $revision"
echo "OS: $os"
echo "Build JDK: $jdk"
echo "$first_sha  Renkan-$first_version.dmg"
echo "$upgrade_sha  Renkan-$upgrade_version.dmg"

step "Installing $first_version"
install "$work/first.dmg" "$first_version"

step "Opening $first_version on a new library"
[ ! -e "$data" ] || fail "A library exists in the scratch home before the first launch"
launch first-new-library
snapshot "$data/library.db" new-library
check fresh "$work/new-library.json"

step "Opening $first_version on the version 23 library"
rm -rf "$data"
mkdir -p "$data"
cp "$work/library-v23.db" "$data/library.db"
launch first-upgraded-library
snapshot "$data/library.db" after-first
check upgraded "$work/seed.json" "$work/after-first.json" "$work/new-library.json"

step "Replacing $first_version with $upgrade_version"
before_swap=$(shasum -a 256 "$data/library.db" | cut -d ' ' -f 1)
install "$work/upgrade.dmg" "$upgrade_version"
[ "$(shasum -a 256 "$data/library.db" | cut -d ' ' -f 1)" = "$before_swap" ] || fail "Replacing the app changed library.db"

step "Opening $upgrade_version on the library"
launch upgrade
snapshot "$data/library.db" after-upgrade
check upgraded "$work/seed.json" "$work/after-upgrade.json" "$work/new-library.json"
check unchanged "$work/after-first.json" "$work/after-upgrade.json"

real_checked=1
compare_real || fail "The real library folder at $real_data changed, or could not be listed, during the run"

step "Passed"
echo "Revision: $revision"
echo "OS: $os"
echo "$first_sha  Renkan-$first_version.dmg"
echo "$upgrade_sha  Renkan-$upgrade_version.dmg"
echo "Installed $first_version, opened a new library and then the version 23 library, replaced the app with $upgrade_version and opened the library again, which it left unchanged."
echo "Log, snapshots and any window captures: $work"

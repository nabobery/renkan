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
#   RENKAN_GRADLE           The command that runs Gradle, split on spaces. Defaults to tools/gradle.sh.
#   RENKAN_LIBRARY_CHECKER  The library checker. Defaults to .github/scripts/check_library_upgrade.py.
#   RENKAN_UPGRADE_FIXTURE  A version 23 library to use instead of writing one with :shared:writeLibraryUpgradeFixture.
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$root"
work=$root/build/macos-installed-check
first_version=1.0.0
upgrade_version=1.0.1
read -r -a gradle <<<"${RENKAN_GRADLE:-$root/tools/gradle.sh}"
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

fail() {
    echo "FAILED: $*" >&2
    exit 1
}

step() { printf '\n== %s\n' "$*"; }

cleanup() {
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
        echo "Stopping Renkan ($pid), which is still running" >&2
        kill -9 "$pid" 2>/dev/null || true
    fi
    if mount | grep -q " on $mountpoint "; then hdiutil detach -quiet "$mountpoint" || hdiutil detach -force -quiet "$mountpoint" || true; fi
}
trap cleanup EXIT

[ "$(uname -s)" = Darwin ] || fail "This check runs on macOS"
[ -f "$checker" ] || fail "No library checker at $checker. It comes with the Windows upgrade check; set RENKAN_LIBRARY_CHECKER to a copy of it."

check() { python3 "$checker" "$@"; }

# The state of the real library folder, which nothing here may change.
real_state() {
    if [ -e "$real_data" ]; then find "$real_data" -maxdepth 1 -exec stat -f '%N %m %z' {} + | sort; else echo absent; fi
}

rm -rf "$work"
mkdir -p "$work/tmp" "$home" "$apps" "$mountpoint"
exec > >(tee "$work/run.log") 2>&1
real_before=$(real_state)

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

step "Packaging $first_version and $upgrade_version from the same commit"
if [ -n "${RENKAN_UPGRADE_FIXTURE:-}" ]; then
    cp "$RENKAN_UPGRADE_FIXTURE" "$work/library-v23.db"
    package "$first_version" first
else
    package "$first_version" first "-Prenkan.upgradeFixture=$work/library-v23.db" :shared:writeLibraryUpgradeFixture
fi
package "$upgrade_version" upgrade
[ -f "$work/library-v23.db" ] || fail "No version 23 library was written"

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
    check_app "$mountpoint/Renkan.app" "$version"
    rm -rf "$app"
    ditto "$mountpoint/Renkan.app" "$app"
    hdiutil detach -quiet "$mountpoint"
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

held() { python3 "$helper" held "$1"; }

# True only when the helper found the lock free, not when it could not tell.
free() {
    local status=0
    held "$1" || status=$?
    [ "$status" = 1 ]
}

open_by_app() { lsof -t -p "$pid" -a "$data/library.db" >/dev/null 2>&1; }

# Waits until the app's downloads settle, as OfflineStore.reconcile leaves them after it takes offline/owner.lock.
wait_settled() {
    local label=$1 copy=$work/$1.settling.db deadline=$((SECONDS + 60)) status report="no consistent copy of the library was taken"
    while :; do
        held "$data/offline/owner.lock" || fail "Renkan let go of offline/owner.lock before its downloads settled"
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
    held "$data/offline/owner.lock" || fail "Renkan let go of offline/owner.lock while its downloads settled"
    echo "$report"
    rm -f "$copy"
}

# Launches the installed app as a person's double-click would, but with the scratch home, and checks that it accepts
# the library, then quits it through its quit handler and checks that it exits with 0 and frees its locks.
launch() {
    local label=$1 window='' deadline status
    echo "Launching $app ($label)"
    env -i HOME="$home" USER="$USER" LOGNAME="$USER" PATH=/usr/bin:/bin:/usr/sbin:/sbin TMPDIR="$work/tmp/" \
        JAVA_TOOL_OPTIONS="-Duser.home=$home -Djava.io.tmpdir=$work/tmp" \
        "$app/Contents/MacOS/Renkan" >"$work/$label.out.log" 2>"$work/$label.err.log" &
    pid=$!

    deadline=$((SECONDS + 90))
    while [ -z "$window" ]; do
        kill -0 "$pid" 2>/dev/null || { cat "$work/$label.err.log"; fail "Renkan exited before showing a window"; }
        [ "$SECONDS" -lt "$deadline" ] || fail "Renkan showed no window within 90 seconds"
        sleep 1
        window=$(window_of "$pid")
    done
    echo "Renkan shows window ${window% *}, ${window#* }"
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
    until held "$data/offline/owner.lock" 2>/dev/null; do
        kill -0 "$pid" 2>/dev/null || fail "Renkan exited before it opened its downloads"
        [ "$SECONDS" -lt "$deadline" ] || fail "Renkan did not take offline/owner.lock within 60 seconds of its window showing, so it did not accept the library"
        sleep 1
    done
    open_by_app || fail "Renkan holds offline/owner.lock but does not have library.db open"
    echo "Renkan accepted the library: it holds offline/owner.lock and has library.db open"
    wait_settled "$label"

    kill -0 "$pid" 2>/dev/null || fail "Renkan quit before it was asked to"
    # The Quit menu item and the Dock send the same Apple event. Renkan's quit handler cancels the system's quit and
    # closes the library before it exits itself, so the event's reply is "User canceled" (-128).
    local reply
    reply=$(osascript -e "tell application \"$app\" to quit" 2>&1) || case "$reply" in
        *'(-128)'*) ;;
        *) echo "$reply"; fail "Could not ask Renkan to quit" ;;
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
    if pgrep -f "$app/Contents/MacOS/Renkan" >/dev/null; then fail "A Renkan process is still running after the app quit"; fi
    [ -f "$data/library.lock" ] || fail "Renkan left no library.lock"
    free "$data/library.lock" || fail "library.lock is still held after Renkan quit"
    free "$data/offline/owner.lock" || fail "offline/owner.lock is still held after Renkan quit"
    if lsof "$data/library.db" >/dev/null 2>&1; then fail "library.db is still open after Renkan quit"; fi
    echo "Renkan quit with exit code 0, and library.lock and offline/owner.lock are free"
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
snapshot "$work/library-v23.db" seed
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

[ "$(real_state)" = "$real_before" ] || fail "The real library folder at $real_data changed"

step "Passed"
echo "Revision: $revision"
echo "OS: $os"
echo "$first_sha  Renkan-$first_version.dmg"
echo "$upgrade_sha  Renkan-$upgrade_version.dmg"
echo "Installed $first_version, opened a new library and then the version 23 library, replaced the app with $upgrade_version and opened the library again, which it left unchanged. The real library folder was not touched."
echo "Log, snapshots and any window captures: $work"

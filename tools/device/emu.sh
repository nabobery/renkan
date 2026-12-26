#!/usr/bin/env bash
# Boots, checks, stops and tests on an Android emulator, with waits that end.
#
#   tools/device/emu.sh up [AVD]              boot headless; the first AVD from `emulator -list-avds` by default
#   tools/device/emu.sh status                list attached devices, and the emulator this script started
#   tools/device/emu.sh down                  stop the emulator this script started, and nothing else
#   tools/device/emu.sh test [--class CLASS]  run :shared:connectedAndroidDeviceTest, optionally one class
#
# Booting checks every few seconds that the emulator process is still alive, so a broken AVD fails at
# once with the end of its log, and gives up after ten minutes. `up` reuses an emulator that is already
# attached, and otherwise boots one on a console port of its own, so it never mistakes another emulator
# for the one it started. `down` stops a process only when its pid and start time match what `up`
# recorded, and keeps that record when the process outlives it. `test` fails when Gradle fails, when a
# test fails, and when no test ran at all; skipped tests do not count as run. Each adb call ends after
# RENKAN_ADB_TIMEOUT seconds, 30 by default.
#
# When `agent-heavy` is on PATH, `up` and `test` run under it holding its `android-device` resource, so
# only one boot or device test runs at a time on the machine, and `up` checks again for an attached
# emulator once it holds the resource. Inside another `agent-heavy run` that lacks the resource,
# agent-heavy refuses to start them. Without agent-heavy, two `test` runs at once in one checkout can
# count each other's results.
set -uo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck source=tools/device/env.sh
. "$root/tools/device/env.sh" || exit 1
state="$root/build/device"
mkdir -p "$state"

die() {
    printf '%s\n' "$1" >&2
    exit 1
}

[ -n "${ANDROID_HOME:-}" ] || die "No Android SDK found. Set ANDROID_HOME, or sdk.dir in local.properties."

adb_timeout=${RENKAN_ADB_TIMEOUT:-30}
case "$adb_timeout" in
    '' | *[!0-9]* | 0) die "RENKAN_ADB_TIMEOUT must be a whole number of seconds above zero." ;;
esac

adb() {
    local status
    python3 -c 'import subprocess, sys
try:
    sys.exit(subprocess.run(sys.argv[2:], stdin=subprocess.DEVNULL, timeout=int(sys.argv[1])).returncode)
except subprocess.TimeoutExpired:
    sys.exit(124)' "$adb_timeout" "$ANDROID_HOME/platform-tools/adb" "$@"
    status=$?
    [ "$status" != 124 ] || printf 'adb %s did not answer in %ss.\n' "$*" "$adb_timeout" >&2
    return "$status"
}

device_list() {
    adb devices || die "adb could not list devices."
}

attached_emulators() {
    device_list | awk '$1 ~ /^emulator-[0-9]+$/ && $2 == "device" {print $1}'
}

attached_devices() {
    device_list | awk 'NR > 1 && $2 == "device" {print $1}'
}

select_device() {
    local devices
    devices=$(attached_devices) || exit 1
    if [ -n "${ANDROID_SERIAL:-}" ]; then
        printf '%s\n' "$devices" | grep -Fxq -- "$ANDROID_SERIAL" || die "ANDROID_SERIAL ($ANDROID_SERIAL) is not attached."
        return 0
    fi
    [ -n "$devices" ] || die "No device is attached. Run tools/device/emu.sh up first."
    [ "$(printf '%s\n' "$devices" | wc -l | tr -d ' ')" = 1 ] || die "More than one device is attached. Set ANDROID_SERIAL to one of them."
    export ANDROID_SERIAL=$devices
}

process_start() {
    local start
    start=$(ps -o lstart= -p "$1" 2>/dev/null) || return 1
    read -r start <<<"$start"
    printf '%s\n' "$start"
}

# Prints the record `up` wrote (pid, start time, serial) while that same process still runs. Callers
# read the file once through this, so one command never mixes two records.
owned_record() {
    local record pid start
    record=$(cat "$state/emulator.pid" 2>/dev/null) || return 1
    { read -r pid; read -r start; } <<<"$record"
    [ -n "$pid" ] && [ -n "$start" ] && [ "$(process_start "$pid")" = "$start" ] || return 1
    printf '%s\n' "$record"
}

# Waits up to $3 seconds for the process with pid $1 and start time $2 to exit. The pid can pass to
# another process once the emulator exits, so each check compares its start time.
exits_within() {
    local deadline=$((SECONDS + $3))
    while [ "$(process_start "$1")" = "$2" ]; do
        [ "$SECONDS" -lt "$deadline" ] || return 1
        sleep 1
    done
}

free_port() {
    local port used
    used=$(device_list | awk '$1 ~ /^emulator-[0-9]+$/ {print $1}') || exit 1
    for port in $(seq 5554 2 5584); do
        if ! printf '%s\n' "$used" | grep -Fxq "emulator-$port"; then
            printf '%s\n' "$port"
            return 0
        fi
    done
    return 1
}

boot() {
    local avd=$1 log="$state/emulator.log" pid start port serial deadline booted
    port=$(free_port) || die "No free emulator console port between 5554 and 5584."
    serial=emulator-$port
    printf 'Booting %s headless as %s.\n' "$avd" "$serial"
    # Its own session, so the emulator outlives this call and a host that ends the caller's process group.
    python3 -c 'import os, sys; os.setsid(); os.execvp(sys.argv[1], sys.argv[1:])' \
        "$ANDROID_HOME/emulator/emulator" -avd "$avd" -port "$port" -no-window -no-snapshot-save \
        -no-boot-anim -gpu swiftshader_indirect >"$log" 2>&1 </dev/null &
    pid=$!
    start=$(process_start "$pid")
    printf '%s\n%s\n%s\n' "$pid" "$start" "$serial" >"$state/emulator.pid"
    deadline=$((SECONDS + 600))
    while :; do
        if ! kill -0 "$pid" 2>/dev/null; then
            rm -f "$state/emulator.pid"
            tail -n 15 "$log" >&2
            die "The emulator exited before it booted. Full log: $log"
        fi
        booted=$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')
        [ "$booted" != 1 ] || break
        if [ "$SECONDS" -ge "$deadline" ]; then
            kill "$pid" 2>/dev/null
            exits_within "$pid" "$start" 10 ||
                die "The emulator did not boot in ten minutes and is still running (pid $pid). Full log: $log"
            rm -f "$state/emulator.pid"
            die "The emulator did not boot in ten minutes. Full log: $log"
        fi
        sleep 3
    done
    printf 'Booted %s as %s (pid %s). Stop it with tools/device/emu.sh down.\n' "$avd" "$serial" "$pid"
}

holds_device() {
    case ",${AGENT_HEAVY_RESOURCES:-}," in *,android-device,*) return 0 ;; esac
    return 1
}

up() {
    local running avd
    running=$(attached_emulators) || exit 1
    if [ -n "$running" ]; then
        printf 'Using the emulator already attached: %s\n' "$(printf '%s' "$running" | tr '\n' ' ')"
        return 0
    fi
    if ! holds_device && command -v agent-heavy >/dev/null 2>&1; then
        exec agent-heavy run --label "emulator boot" --resource android-device -- "$0" up "$@"
    fi
    avd=${1:-$("$ANDROID_HOME/emulator/emulator" -list-avds </dev/null 2>/dev/null | head -n 1)}
    [ -n "$avd" ] || die "No AVD exists. Create one in Android Studio's Device Manager or with avdmanager."
    boot "$avd"
}

status() {
    local record pid start serial
    device_list | awk 'NR > 1 && NF' || exit 1
    if record=$(owned_record); then
        { read -r pid; read -r start; read -r serial; } <<<"$record"
        printf 'Started here: pid %s, %s\n' "$pid" "$serial"
    fi
}

down() {
    local record pid start serial running
    if ! record=$(owned_record); then
        running=$(attached_emulators) || exit 1
        [ -z "$running" ] || die "This script did not start the attached emulator, so it leaves it running."
        echo "No emulator started by this script is running."
        return 0
    fi
    { read -r pid; read -r start; read -r serial; } <<<"$record"
    [ -z "$serial" ] || adb -s "$serial" emu kill >/dev/null 2>&1
    if ! exits_within "$pid" "$start" 30; then
        kill "$pid" 2>/dev/null
        exits_within "$pid" "$start" 10 || die "The emulator (pid $pid) is still running. Its record stays, so down can try again."
    fi
    # A later `up` may have recorded an emulator of its own meanwhile; that record stays.
    if [ "$(cat "$state/emulator.pid" 2>/dev/null)" = "$record" ]; then
        rm -f "$state/emulator.pid"
    fi
    printf 'Stopped the emulator (pid %s).\n' "$pid"
}

device_test() {
    local class="" marker status counts tests failed skipped
    while [ $# -gt 0 ]; do
        case "$1" in
            --class)
                [ -n "${2:-}" ] || die "--class needs a test class name."
                class=$2
                shift 2
                ;;
            *) die "Unknown argument: $1" ;;
        esac
    done
    select_device
    if ! holds_device && command -v agent-heavy >/dev/null 2>&1; then
        # Holding the android-device resource from here on means every result newer than the marker
        # is this run's.
        exec agent-heavy run --label "device test" --resource android-device -- "$0" test ${class:+--class "$class"}
    fi
    marker=$(mktemp "$state/test-start.XXXXXX")
    local args=(:shared:connectedAndroidDeviceTest)
    [ -z "$class" ] || args+=("-Pandroid.testInstrumentationRunnerArguments.class=$class")
    "$root/tools/gradle.sh" -- "${args[@]}"
    status=$?
    counts=$(find "$root/shared/build/outputs" -path '*androidTest-results*' -name 'TEST-*.xml' \
        -newer "$marker" -print0 2>/dev/null | python3 -c '
import sys, xml.etree.ElementTree as ET
tests = failed = skipped = 0
for path in filter(None, sys.stdin.buffer.read().split(b"\0")):
    for suite in ET.parse(path.decode()).getroot().iter("testsuite"):
        skipped += int(suite.get("skipped", 0))
        tests += int(suite.get("tests", 0)) - int(suite.get("skipped", 0))
        failed += int(suite.get("failures", 0)) + int(suite.get("errors", 0))
print(tests, failed, skipped)')
    rm -f "$marker"
    read -r tests failed skipped <<<"${counts:-0 0 0}"
    printf 'Device tests on %s: %s tests, %s failed, %s skipped.\n' "$ANDROID_SERIAL" "$tests" "$failed" "$skipped"
    [ "$status" = 0 ] || exit "$status"
    [ "$tests" -gt 0 ] || die "No device tests ran. Check the class name and that the device is unlocked."
    [ "$failed" = 0 ] || exit 1
}

command=${1:-}
[ $# -eq 0 ] || shift
case "$command" in
    up) up "$@" ;;
    status) status ;;
    down) down ;;
    test) device_test "$@" ;;
    *) die "Usage: tools/device/emu.sh up [AVD] | status | down | test [--class CLASS]" ;;
esac

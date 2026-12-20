#!/bin/sh
# Measures the capacity scenarios on an Android emulator, one instrumentation process per run.
# It builds nothing. Run
#   ./gradlew :shared:assembleAndroidDeviceTest
# first. Each environment variable below is optional.
#
#   AVD       the virtual device to boot when none is attached (default renkan_capacity)
#   RUNS      how many times each entry runs (default 5)
#   ENTRIES   a space separated list of scenario:Shape:chapters (default the entries of matrix.txt)
#   HEAPS     the heap classes to measure, in MiB (default the device's memory class and 128)
#   OUT       where the results and the device report go (default shared/build/capacity/emulator)
#
# Every figure stays in build/, which nothing commits.
set -eu

SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
ADB="$SDK/platform-tools/adb"
EMULATOR="$SDK/emulator/emulator"
AVD=${AVD:-renkan_capacity}
RUNS=${RUNS:-5}
OUT=${OUT:-shared/build/capacity/emulator}
PACKAGE=app.renkan.shared.test
RUNNER="$PACKAGE/androidx.test.runner.AndroidJUnitRunner"
CLASS=app.renkan.capacity.CapacityDeviceTest
APK=${APK:-shared/build/outputs/apk/androidTest/shared-androidTest.apk}
KEPT=capacity/kept/library.db

root=$(cd "$(dirname "$0")/../.." && pwd)
case "$OUT" in /*) ;; *) OUT="$root/$OUT" ;; esac
case "$APK" in /*) ;; *) APK="$root/$APK" ;; esac
MATRIX="$root/tools/capacity/matrix.txt"
RESULTS="$OUT/results.jsonl"
STOPPED=0
mkdir -p "$OUT"

die() {
    printf '%s\n' "$1" >&2
    exit 1
}

[ -x "$ADB" ] || die "No adb at $ADB. Set ANDROID_HOME to the Android SDK."
[ -f "$APK" ] || die "No test APK at $APK. Run ./gradlew :shared:assembleAndroidDeviceTest first."
AAPT=
for aapt in "$SDK"/build-tools/*/aapt; do
    if [ -x "$aapt" ]; then AAPT="$aapt"; fi
done
[ -n "$AAPT" ] || die "No aapt in Android SDK build-tools."
badging=$("$AAPT" dump badging "$APK") || die "aapt could not inspect $APK."
package=$(printf '%s\n' "$badging" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
[ "$package" = "$PACKAGE" ] || die "Expected $PACKAGE. Rebuild without renkan.capacityNormalHeap."

# Every entry of the matrix, which both scripts read: one scenario:Shape:chapters per line, # comments.
matrix_entries() {
    [ -f "$MATRIX" ] || die "No matrix at $MATRIX."
    sed -e 's/#.*//' "$MATRIX" | tr -d '\r' | awk 'NF { printf "%s ", $1 }'
}

ENTRIES=${ENTRIES:-$(matrix_entries)}

select_emulator() {
    serials=$("$ADB" devices | awk '$1 ~ /^emulator-[0-9]+$/ && $2 == "device" {print $1}')
    if [ -n "${ANDROID_SERIAL:-}" ]; then
        printf '%s\n' "$serials" | grep -Fxq -- "$ANDROID_SERIAL" || die "ANDROID_SERIAL must name an attached emulator."
        return 0
    fi
    [ -n "$serials" ] || return 1
    [ "$(printf '%s\n' "$serials" | wc -l)" -eq 1 ] || die "More than one emulator is attached."
    export ANDROID_SERIAL="$serials"
}

# Waits for a device to answer, and gives up after two minutes rather than waiting on one that never comes.
wait_for_device() {
    "$ADB" -e wait-for-device >/dev/null 2>&1 &
    waiter=$!
    waited=0
    while kill -0 "$waiter" 2>/dev/null; do
        if [ "$waited" -ge 120 ]; then
            kill "$waiter" 2>/dev/null || true
            die "No device answered within two minutes. See $OUT/emulator.log."
        fi
        sleep 2
        waited=$((waited + 2))
    done
    wait "$waiter" || die "The device went away while it was being waited for."
}

boot() {
    printf 'Booting %s headless, which takes a while.\n' "$AVD"
    "$EMULATOR" -avd "$AVD" -no-window -no-snapshot -no-boot-anim -gpu swiftshader_indirect \
        >"$OUT/emulator.log" 2>&1 &
    wait_for_device
    select_emulator || die "No emulator is attached."
    waited=0
    while [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" != "1" ]; do
        [ "$waited" -lt 600 ] || die "The emulator did not boot in ten minutes. See $OUT/emulator.log."
        sleep 5
        waited=$((waited + 5))
    done
}

# The heap the system gives a regular app, or a large one, in MiB.
memory_class() {
    value=$("$ADB" shell getprop "dalvik.vm.$1" 2>/dev/null | tr -d '\r')
    printf '%s' "$value" | sed 's/[^0-9].*//'
}

report_device() {
    growth=$(memory_class heapgrowthlimit)
    large=$(memory_class heapsize)
    {
        printf 'model: %s\n' "$("$ADB" shell getprop ro.product.model | tr -d '\r')"
        printf 'api: %s\n' "$("$ADB" shell getprop ro.build.version.sdk | tr -d '\r')"
        printf 'abi: %s\n' "$("$ADB" shell getprop ro.product.cpu.abi | tr -d '\r')"
        printf 'memory class: %s MiB, large: %s MiB\n' "${growth:-unknown}" "${large:-unknown}"
        printf '\n'
        "$ADB" shell dumpsys meminfo | sed -n '1,40p'
        printf '\n'
        "$ADB" shell df /data
    } >"$OUT/device.txt"
    printf 'Wrote %s\n' "$OUT/device.txt"
}

if ! select_emulator; then
    [ -x "$EMULATOR" ] || die "No emulator is attached and no emulator is at $EMULATOR."
    boot
fi
report_device

HEAPS=${HEAPS:-}
if [ -z "$HEAPS" ]; then
    growth=$(memory_class heapgrowthlimit)
    if [ -n "$growth" ]; then
        HEAPS=$(printf '%s\n' "$growth" 128 | awk '!seen[$0]++' | tr '\n' ' ')
    else
        HEAPS=128
    fi
fi

# Where the test writes its result. It goes with the app's data, so the file holds one line per run.
RESULT_FILE="/sdcard/Android/data/$PACKAGE/files/capacity-result.jsonl"

last_result() {
    "$ADB" shell "cat $RESULT_FILE" 2>/dev/null | tr -d '\r' | tail -n 1
}

# Removes the result file, and fails when it outlives its removal, since a line would then be an earlier run's.
remove_result() {
    "$ADB" shell "rm -f $RESULT_FILE" >/dev/null 2>&1 || true
    if "$ADB" shell "ls $RESULT_FILE" >/dev/null 2>&1; then
        die "The result file $RESULT_FILE outlived its removal, so a line cannot be told from an earlier run's."
    fi
}

# Clears the app's data, which takes its result file with it.
clear_run() {
    "$ADB" shell pm clear "$PACKAGE" >/dev/null 2>&1 || true
    remove_result
}

# Prints the line the app left when it is the result of this entry at this heap for this run, and fails otherwise.
matching_result() {
    line=$(last_result)
    [ -n "$line" ] || return 1
    printf '%s' "$line" | python3 -c '
import json
import sys

entry, heap, run = sys.argv[1:4]
parts = entry.split(":")
expected = {
    "scenario": parts[0].lower(),
    "shape": parts[1].lower(),
    "chapters": int(parts[2]),
    "heapClassMiB": int(heap),
    "run": int(run),
}
try:
    found = json.loads(sys.stdin.read())
except json.JSONDecodeError:
    sys.exit(1)
for key, value in expected.items():
    if str(found.get(key)) != str(value):
        sys.exit(1)
print(json.dumps(found))
' "$1" "$2" "$3"
}

# One line that a runner writes itself, in the shape the summariser reads.
synthetic_line() {
    python3 - "$@" <<'PY'
import json
import sys

entry, heap, run, outcome, passed, reason = sys.argv[1:7]
parts = entry.split(":")
print(json.dumps({
    "platform": "android",
    "heapClassMiB": int(heap),
    "maxMemory": 0,
    "productionAvailableBytes": 0,
    "availableBytes": 0,
    "previewShareBytes": 0,
    "mergeShareBytes": 0,
    "mergeReservedPeakBytes": 0,
    "admitted": False,
    "ballastBytes": 0,
    "memoryClassMiB": None,
    "largeMemoryClassMiB": None,
    "scenario": parts[0].lower(),
    "shape": parts[1].lower(),
    "chapters": int(parts[2]),
    "seed": 0,
    "run": int(run),
    "outcome": outcome,
    "passed": passed == "true",
    "reason": reason,
    "timings": {},
    "memory": {},
    "disk": {},
    "freeBytesDb": 0,
    "freeBytesStaging": 0,
    "diskGate": {"freeBytes": 0, "neededBytes": 0, "passed": False},
    "restoreUsage": [],
    "mergeUsage": [],
    "expected": {},
    "found": {},
    "checks": {},
}))
PY
}

# The host's time in UTC, so that a run can be set beside anything else the machine was doing.
now() {
    date -u +%Y-%m-%dT%H:%M:%SZ
}

# The line with the host times of the process that made it, from the start of that process to its end.
stamped() {
    printf '%s' "$1" | python3 -c '
import json
import sys

line = json.loads(sys.stdin.read())
line["hostStartedAt"], line["hostEndedAt"] = sys.argv[1:3]
print(json.dumps(line))
' "${STARTED_AT:-}" "${ENDED_AT:-}"
}

record_line() {
    stamped "$1" >>"$RESULTS" || die "No line could be stamped for the run."
}

# One line for a run that ended without leaving one of its own, which is what a killed or crashed one leaves.
record_failed() {
    line=$(synthetic_line "$1" "$2" "$3" processEnded false "$4") || die "No line could be written for $1 run $3."
    record_line "$line"
    printf '  %s\n' "$4"
}

# One line for a cold run whose setup restore was refused by the preview limits, as that restore expected.
record_refused_by_limits() {
    reason="its setup restore was refused by the preview limits, as expected"
    line=$(synthetic_line "$1" "$2" "$3" refusedByPreviewLimits true "$reason") || die "No line could be written for $1 run $3."
    record_line "$line"
    printf '  %s\n' "$reason"
}

# Prints the outcome of a setup line that passed, and fails when the line did not pass at all.
setup_outcome() {
    printf '%s' "$1" | python3 -c '
import json
import sys

try:
    found = json.loads(sys.stdin.read())
except json.JSONDecodeError:
    sys.exit(1)
if found.get("passed") is not True:
    sys.exit(1)
print(str(found.get("outcome", "")).lower())
'
}

# Runs one instrumentation process, and ends it past [limit] seconds so that a stuck run costs one line
# rather than the rest of the matrix. STOPPED says whether it had to be ended.
instrument() {
    limit=$1
    shift
    STOPPED=0
    INSTRUMENT_FAILED=0
    STARTED_AT=$(now)
    "$ADB" shell "$@" >"$OUT/instrument.log" 2>&1 &
    watcher=$!
    waited=0
    while kill -0 "$watcher" 2>/dev/null; do
        if [ "$waited" -ge "$limit" ]; then
            kill "$watcher" 2>/dev/null || true
            "$ADB" shell am force-stop "$PACKAGE" >/dev/null 2>&1 || true
            STOPPED=1
            ENDED_AT=$(now)
            return 1
        fi
        sleep 5
        waited=$((waited + 5))
    done
    if ! wait "$watcher"; then INSTRUMENT_FAILED=1; fi
    if ! grep -Eq '^OK \([0-9]+ tests?\)' "$OUT/instrument.log"; then INSTRUMENT_FAILED=1; fi
    ENDED_AT=$(now)
    return 0
}

entries=$(printf '%s' "$ENTRIES" | wc -w | tr -d ' ')
printf 'Measuring %s entry(s), %s run(s) each, at %s MiB of heap\n' "$entries" "$RUNS" "$HEAPS"

"$ADB" install -r -t "$APK" >/dev/null || die "The test APK would not install."

for heap in $HEAPS; do
    for entry in $ENTRIES; do
        chapters=${entry##*:}
        limit=$((240 + chapters * 3 / 1000))
        run=1
        while [ "$run" -le "$RUNS" ]; do
            printf '%s at %s MiB, run %s of %s\n' "$entry" "$heap" "$run" "$RUNS"
            clear_run
            case $entry in
            cold:*)
                # The library the cold open reads is kept by a restore in a process of its own, and the line
                # that restore leaves is a precondition only: the cold run is what is recorded, and its
                # setup's line is dropped before the cold process writes its own.
                recipe=${entry#*:}
                instrument "$limit" am instrument -w -r -e class "$CLASS" \
                    -e renkan.capacity "restore:$recipe" \
                    -e renkan.capacityRun "$run" \
                    -e renkan.capacityHeap "$heap" \
                    -e renkan.capacityKeep true \
                    "$RUNNER" || true
                # What the setup had to say, and whether it had to be stopped, is read before the cold process
                # replaces both the result file and STOPPED with its own.
                setup_stopped=$STOPPED
                setup_failed=$INSTRUMENT_FAILED
                setup=$(matching_result "restore:$recipe" "$heap" "$run") || setup=""
                remove_result
                outcome=""
                if [ -n "$setup" ]; then
                    outcome=$(setup_outcome "$setup") || outcome=""
                fi
                if [ "$setup_stopped" = "1" ]; then
                    record_failed "$entry" "$heap" "$run" "its setup restore was stopped after $limit seconds"
                elif [ "$setup_failed" = "1" ]; then
                    record_failed "$entry" "$heap" "$run" "its setup instrumentation did not complete successfully"
                elif [ -z "$outcome" ]; then
                    record_failed "$entry" "$heap" "$run" "its setup restore did not pass"
                elif [ "$outcome" = "refusedbypreviewlimits" ]; then
                    # A small class refuses the file before its write, so no library was kept to open cold: the
                    # pair is recorded as that same expected refusal, and no cold process is started.
                    record_refused_by_limits "$entry" "$heap" "$run"
                elif [ "$outcome" != "imported" ]; then
                    record_failed "$entry" "$heap" "$run" "its setup restore ended as $outcome"
                else
                    instrument "$limit" am instrument -w -r -e class "$CLASS" \
                        -e renkan.capacity "$entry" \
                        -e renkan.capacityRun "$run" \
                        -e renkan.capacityHeap "$heap" \
                        -e renkan.capacityColdFrom "$KEPT" \
                        "$RUNNER" || true
                    if [ "$STOPPED" = "1" ]; then
                        record_failed "$entry" "$heap" "$run" "it was stopped after $limit seconds"
                    elif [ "$INSTRUMENT_FAILED" = "1" ]; then
                        record_failed "$entry" "$heap" "$run" "instrumentation did not complete successfully"
                    elif line=$(matching_result "$entry" "$heap" "$run"); then
                        record_line "$line"
                    else
                        record_failed "$entry" "$heap" "$run" "it wrote no result for this run"
                    fi
                fi
                ;;
            *)
                instrument "$limit" am instrument -w -r -e class "$CLASS" \
                    -e renkan.capacity "$entry" \
                    -e renkan.capacityRun "$run" \
                    -e renkan.capacityHeap "$heap" \
                    "$RUNNER" || true
                if [ "$STOPPED" = "1" ]; then
                    record_failed "$entry" "$heap" "$run" "it was stopped after $limit seconds"
                elif [ "$INSTRUMENT_FAILED" = "1" ]; then
                    record_failed "$entry" "$heap" "$run" "instrumentation did not complete successfully"
                elif line=$(matching_result "$entry" "$heap" "$run"); then
                    record_line "$line"
                else
                    record_failed "$entry" "$heap" "$run" "it wrote no result for this run"
                fi
                ;;
            esac
            run=$((run + 1))
        done
    done
done

printf 'Wrote %s\n' "$RESULTS"
printf 'Summarise it with: python3 %s %s\n' "$root/tools/capacity/summarize.py" "$RESULTS"
printf 'The emulator is left running. Stop it with: %s -s %s emu kill\n' "$ADB" "$ANDROID_SERIAL"

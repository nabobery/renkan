#!/bin/sh
# Measures the capacity scenarios on an Android emulator, or on a device that is already attached, one
# instrumentation process a run, and keeps what each run measured. It builds nothing: run
#   ./gradlew :shared:assembleAndroidDeviceTest
# first. Each environment variable below is optional.
#
#   AVD       the virtual device to boot when none is attached (default renkan_m23b)
#   RUNS      how many times each entry runs (default 5)
#   ENTRIES   a space separated list of scenario:Shape:chapters (default the whole matrix)
#   HEAPS     the heap classes to measure, in MiB (default the device's memory class and 128)
#   OUT       where the results and the device report go (default shared/build/capacity/emulator)
#
# Every figure stays in build/, which nothing commits.
set -eu

SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
ADB="$SDK/platform-tools/adb"
EMULATOR="$SDK/emulator/emulator"
AVD=${AVD:-renkan_m23b}
RUNS=${RUNS:-5}
OUT=${OUT:-shared/build/capacity/emulator}
ALLOWANCE_MIB=${ALLOWANCE_MIB:-64}
PACKAGE=app.renkan.shared.test
RUNNER="$PACKAGE/androidx.test.runner.AndroidJUnitRunner"
CLASS=app.renkan.capacity.CapacityDeviceTest
APK=${APK:-shared/build/outputs/apk/androidTest/shared-androidTest.apk}
KEPT=capacity/kept/library.db

root=$(cd "$(dirname "$0")/../.." && pwd)
OUT="$root/$OUT"
APK="$root/$APK"
RESULTS="$OUT/results.jsonl"
mkdir -p "$OUT"

die() {
    printf '%s\n' "$1" >&2
    exit 1
}

[ -x "$ADB" ] || die "No adb at $ADB. Set ANDROID_HOME to the Android SDK."
[ -f "$APK" ] || die "No test APK at $APK. Run ./gradlew :shared:assembleAndroidDeviceTest first."

# The whole matrix: each shape over the three library sizes, then the two refusals. The over-cap run
# passes the cap the harness defines by one chapter.
default_entries() {
    for chapters in 1000 20000 200000; do
        for entry in restore:Uniform restore:Skew restore:LargestTitle restore:WideText \
            merge:Uniform mergeMeasured:Uniform mergeMeasured:Skew rollback:Uniform cold:Uniform; do
            printf '%s:%s\n' "$entry" "$chapters"
        done
    done
    printf '%s\n' noCapacity:Uniform:1000 overCap:Uniform:1001
}

ENTRIES=${ENTRIES:-$(default_entries | tr '\n' ' ')}

attached() {
    "$ADB" devices | grep -qw device
}

boot() {
    printf 'Booting %s headless, which takes a while.\n' "$AVD"
    "$EMULATOR" -avd "$AVD" -no-window -no-snapshot -no-boot-anim -gpu swiftshader_indirect \
        >"$OUT/emulator.log" 2>&1 &
    "$ADB" wait-for-device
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

if ! attached; then
    [ -x "$EMULATOR" ] || die "No device is attached and no emulator is at $EMULATOR."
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

# One line for a run that left none of its own, in the shape the summariser reads.
failed_line() {
    python3 - "$@" <<'PY'
import json
import sys

entry, heap, run, reason = sys.argv[1:5]
parts = entry.split(":")
print(json.dumps({
    "platform": "android",
    "heapClassMiB": int(heap),
    "maxMemory": 0,
    "productionAvailableBytes": 0,
    "availableBytes": 0,
    "mergeAllowanceBytes": 0,
    "admissibleUnderCurrentAccounting": True,
    "ballastBytes": 0,
    "memoryClassMiB": None,
    "largeMemoryClassMiB": None,
    "scenario": parts[0].lower(),
    "shape": parts[1].lower(),
    "chapters": int(parts[2]),
    "seed": 0,
    "run": int(run),
    "outcome": "processEnded",
    "passed": False,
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

# Runs one instrumentation process, and ends it past [limit] seconds so that a stuck run costs one line
# rather than the rest of the matrix. STOPPED says whether it had to be ended.
instrument() {
    limit=$1
    shift
    STOPPED=0
    "$ADB" shell "$@" >"$OUT/instrument.log" 2>&1 &
    watcher=$!
    waited=0
    while kill -0 "$watcher" 2>/dev/null; do
        if [ "$waited" -ge "$limit" ]; then
            kill "$watcher" 2>/dev/null || true
            "$ADB" shell am force-stop "$PACKAGE" >/dev/null 2>&1 || true
            STOPPED=1
            return 1
        fi
        sleep 5
        waited=$((waited + 5))
    done
    wait "$watcher" || true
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
            "$ADB" shell pm clear "$PACKAGE" >/dev/null 2>&1 || true
            case $entry in
            cold:*)
                # The library the cold open reads is kept by a restore first, in a process of its own,
                # and no run clears the app's data between the two.
                instrument "$limit" am instrument -w -r -e class "$CLASS" \
                    -e renkan.capacity "restore:${entry#*:}" \
                    -e renkan.capacityRun "$run" \
                    -e renkan.capacityHeap "$heap" \
                    -e renkan.capacityKeep true \
                    "$RUNNER" || true
                instrument "$limit" am instrument -w -r -e class "$CLASS" \
                    -e renkan.capacity "$entry" \
                    -e renkan.capacityRun "$run" \
                    -e renkan.capacityHeap "$heap" \
                    -e renkan.capacityMergeAllowanceMiB "$ALLOWANCE_MIB" \
                    -e renkan.capacityColdFrom "$KEPT" \
                    "$RUNNER" || true
                ;;
            *)
                instrument "$limit" am instrument -w -r -e class "$CLASS" \
                    -e renkan.capacity "$entry" \
                    -e renkan.capacityRun "$run" \
                    -e renkan.capacityHeap "$heap" \
                    -e renkan.capacityMergeAllowanceMiB "$ALLOWANCE_MIB" \
                    "$RUNNER" || true
                ;;
            esac
            line=$(last_result)
            if [ -n "$line" ]; then
                printf '%s\n' "$line" >>"$RESULTS"
            else
                if [ "$STOPPED" = "1" ]; then
                    reason="it was stopped after $limit seconds"
                else
                    reason="it wrote no result"
                fi
                printf '%s\n' "$(failed_line "$entry" "$heap" "$run" "$reason")" >>"$RESULTS"
                printf '  %s\n' "$reason"
            fi
            run=$((run + 1))
        done
    done
done

printf 'Wrote %s\n' "$RESULTS"
printf 'Summarise it with: python3 %s %s\n' "$root/tools/capacity/summarize.py" "$RESULTS"
printf 'The emulator is left running. Stop it with: %s emu kill\n' "$ADB"

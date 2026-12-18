#!/bin/sh
# Measures the capacity scenarios on the desktop JVM, in a JVM of its own for each run, and keeps what
# each run measured. Each environment variable below is optional.
#
#   RUNS      how many times each entry runs (default 5)
#   ENTRIES   a space separated list of scenario:Shape:chapters (default the whole matrix)
#   HEAPS     the heap classes to measure, in MiB (default "512 1024 2048")
#   OUT       where the results go (default shared/build/capacity/desktop)
#
# Every figure stays in build/, which nothing commits.
set -eu

RUNS=${RUNS:-5}
HEAPS=${HEAPS:-"512 1024 2048"}
OUT=${OUT:-shared/build/capacity/desktop}
ALLOWANCE_MIB=${ALLOWANCE_MIB:-64}

root=$(cd "$(dirname "$0")/../.." && pwd)
OUT="$root/$OUT"
mkdir -p "$OUT"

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

if [ -z "${ENTRIES:-}" ]; then
    ENTRIES=$(default_entries | tr '\n' ' ')
fi

# The harness reads one comma separated list and one comma separated heap list.
capacity=$(printf '%s' "$ENTRIES" | tr ' ' ',')
heaps=$(printf '%s' "$HEAPS" | tr ' ' ',')

printf 'Measuring %s, at heap classes %s, %s run(s) each\n' "$capacity" "$heaps" "$RUNS"

"$root/gradlew" --offline --max-workers=2 :shared:jvmTest \
    --tests 'app.renkan.capacity.CapacityDesktopTest' \
    -Prenkan.capacity="$capacity" \
    -Prenkan.capacityRuns="$RUNS" \
    -Prenkan.capacityHeaps="$heaps" \
    -Prenkan.capacityOut="$OUT" \
    -Prenkan.capacityMergeAllowanceMiB="$ALLOWANCE_MIB"

printf 'Wrote %s\n' "$OUT/results.jsonl"
printf 'Summarise it with: python3 %s %s\n' "$root/tools/capacity/summarize.py" "$OUT/results.jsonl"

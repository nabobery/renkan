#!/bin/sh
# Measures the capacity scenarios on the desktop JVM, in a JVM of its own for each run, and keeps what
# each run measured. Each environment variable below is optional.
#
#   RUNS      how many times each entry runs (default 5)
#   ENTRIES   a space separated list of scenario:Shape:chapters (default the entries of matrix.txt)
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
case "$OUT" in /*) ;; *) OUT="$root/$OUT" ;; esac
MATRIX="$root/tools/capacity/matrix.txt"
mkdir -p "$OUT"

# Every entry of the matrix, which both scripts read: one scenario:Shape:chapters per line, # comments.
matrix_entries() {
    [ -f "$MATRIX" ] || {
        printf 'No matrix at %s\n' "$MATRIX" >&2
        exit 1
    }
    sed -e 's/#.*//' "$MATRIX" | tr -d '\r' | awk 'NF { printf "%s ", $1 }'
}

if [ -z "${ENTRIES:-}" ]; then
    ENTRIES=$(matrix_entries)
fi

# The harness reads one comma separated list and one comma separated heap list.
capacity=$(printf '%s' "$ENTRIES" | tr ' ' ',')
heaps=$(printf '%s' "$HEAPS" | awk '{ for (i = 1; i <= NF; i++) { printf "%s%s", sep, $i; sep = "," } }')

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

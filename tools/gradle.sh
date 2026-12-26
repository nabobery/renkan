#!/usr/bin/env bash
# Runs the Gradle wrapper with a JDK 21, prints a short summary and returns Gradle's own exit status.
#
#   tools/gradle.sh [--online] [--verbose] [--] <gradle arguments...>
#
# It adds --offline unless --online is given, --max-workers=2 and --console=plain unless the caller
# passes its own. Every argument reaches Gradle unchanged, spaces included. The full output goes to a
# new log under build/gradle-logs/; --verbose also streams it. The summary keeps failing tasks,
# compiler errors, test counts and the build result, then names the log.
#
# When `agent-heavy` is on PATH, Gradle runs in one of its machine-wide slots, so parallel sessions on
# one machine share a bounded number of heavy jobs. Exit status 75 then means Gradle did not start
# because every slot stayed busy.
set -uo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
online=0
verbose=0
while [ $# -gt 0 ]; do
    case "$1" in
        --online) online=1; shift ;;
        --verbose) verbose=1; shift ;;
        --) shift; break ;;
        *) break ;;
    esac
done
[ $# -gt 0 ] || { echo "Usage: tools/gradle.sh [--online] [--verbose] [--] <gradle arguments...>" >&2; exit 2; }

# shellcheck source=tools/device/env.sh
. "$root/tools/device/env.sh" || exit 1

has_prefix() {
    local prefix=$1 arg
    shift
    for arg in "$@"; do
        case "$arg" in "$prefix"*) return 0 ;; esac
    done
    return 1
}

args=()
[ "$online" = 1 ] || has_prefix --offline "$@" || args+=(--offline)
has_prefix --max-workers "$@" || args+=(--max-workers=2)
has_prefix --console "$@" || args+=(--console=plain)
args+=("$@")

log_dir="$root/build/gradle-logs"
mkdir -p "$log_dir"
log="$log_dir/$(date +%Y%m%d-%H%M%S)-$$.log"
: >"$log"

gradle=("$root/gradlew" -p "$root" "${args[@]}")
# The inner script expands its own arguments, so the single quotes are intended.
# shellcheck disable=SC2016
if [ "$verbose" = 1 ]; then
    runner=(bash -c 'log=$1; shift; "$@" 2>&1 | tee -a "$log"; exit "${PIPESTATUS[0]}"' gradle "$log")
else
    runner=(bash -c 'log=$1; shift; exec "$@" >>"$log" 2>&1' gradle "$log")
fi
if [ "${AGENT_HEAVY_HELD:-0}" != 1 ] && command -v agent-heavy >/dev/null 2>&1; then
    label=gradle
    for arg in "$@"; do
        case "$arg" in -*) ;; *) label="gradle $arg"; break ;; esac
    done
    agent-heavy run --label "$label" -- "${runner[@]}" "${gradle[@]}" </dev/null
else
    "${runner[@]}" "${gradle[@]}" </dev/null
fi
status=$?

if [ "$status" = 75 ] && [ ! -s "$log" ]; then
    echo "Gradle did not start: the machine's heavy-job slots stayed busy. Retry once later."
    exit 75
fi

grep -E '^(> Task .* FAILED|FAILURE: |e: |w: .*error|[0-9]+ tests? completed|BUILD (SUCCESSFUL|FAILED))' "$log" | head -n 40
if [ "$status" != 0 ]; then
    sed -n '/^\* What went wrong:/,/^\* Try:/p' "$log" | head -n 20
fi
echo "Gradle exited $status. Full log: $log"
exit "$status"

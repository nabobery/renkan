#!/bin/sh
# Build the test extension against the host's SQLite headers. SQLite supplies the API at load time.
set -eu
cd "$(dirname "$0")/../.."
: "${SQLITE_INCLUDE:?Set SQLITE_INCLUDE to a directory with upstream sqlite3.h and sqlite3ext.h}"
out=shared/build/capacity
mkdir -p "$out"
case "${1:-}" in
    desktop)
        cc -Wall -Wextra -Werror -O2 -fPIC -shared -I"$SQLITE_INCLUDE" tools/capacity/cache.c -o "$out/librenkan_cache.so"
        ;;
    android)
        : "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the NDK directory}"
        set -- "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android26-clang
        mkdir -p "$out/jniLibs/arm64-v8a"
        "$1" -Wall -Wextra -Werror -O2 -fPIC -shared -Wl,-z,max-page-size=16384 -Wl,--no-undefined \
            -I"$SQLITE_INCLUDE" tools/capacity/cache.c -o "$out/jniLibs/arm64-v8a/librenkan_cache.so"
        ;;
    *) echo "Usage: sh tools/capacity/build-cache.sh desktop|android" >&2; exit 1 ;;
esac

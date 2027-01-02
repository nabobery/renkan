#!/bin/sh
# Run from the build share, before mounting the work disk.
set -eu
export LC_ALL=C
lock=./in/buildenv.lock
sed -n 's/^apk //p' "$lock" > ./out/expected-apks
sed -n 's/^installed //p' "$lock" > ./out/expected-installed
test -s ./out/expected-apks && test -s ./out/expected-installed || exit 1
(cd ./apk-cache && sha256sum *.apk | sort -k2) > ./out/buildenv-apks.sha256
cmp ./out/expected-apks ./out/buildenv-apks.sha256
apk add --quiet --no-network --force-non-repository --repositories-file /dev/null ./apk-cache/*.apk
apk info -v | sort > ./out/buildenv-installed.txt
cmp ./out/expected-installed ./out/buildenv-installed.txt
apk info -e $(cat ./in/buildenv-packages) > /dev/null

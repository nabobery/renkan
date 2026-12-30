#!/bin/sh
# Runs inside the trusted build guest. Reads /share/in, writes /share/out, builds on the work disk at /work.
# Steps: config | kernel RUN | rootfs RUN
set -eu
step="$1"
run="${2:-1}"
SOURCE=linux-6.18.71
export LC_ALL=C TZ=UTC SOURCE_DATE_EPOCH=0
export KBUILD_BUILD_TIMESTAMP="Thu Jan  1 00:00:00 UTC 1970" KBUILD_BUILD_USER=renkan KBUILD_BUILD_HOST=renkan KBUILD_BUILD_VERSION=1
mkdir -p /share/out

echo https://dl-cdn.alpinelinux.org/alpine/v3.25/main > /etc/apk/repositories
apk add --quiet --cache-dir /share/apk-cache $(cat /share/in/buildenv-packages)
apk info -v | sort > /share/out/buildenv-installed.txt
(cd /share/apk-cache && sha256sum *.apk | sort -k2) > /share/out/buildenv-apks.sha256

if ! blkid /dev/vda | grep -q ext4; then mkfs.ext4 -q -F /dev/vda; fi
mkdir -p /work
mount /dev/vda /work

unpack() {
  rm -rf /work/k
  mkdir -p /work/k
  tar -xJf "/share/in/$SOURCE.tar.xz" -C /work/k
}

case "$step" in
config)
  unpack
  cd "/work/k/$SOURCE"
  make ARCH=arm64 tinyconfig > /dev/null
  scripts/kconfig/merge_config.sh -m .config /share/in/kernel.fragment 2>&1 | tee /share/out/merge.log
  make ARCH=arm64 olddefconfig > /dev/null
  missing=0
  grep -E '^(CONFIG_[A-Z0-9_]+=|# CONFIG_[A-Z0-9_]+ is not set)' /share/in/kernel.fragment | while read -r line; do
    grep -qxF "$line" .config || { echo "config: not applied: $line"; exit 1; }
  done
  cp .config /share/out/kernel.config
  ;;
kernel)
  unpack
  cd "/work/k/$SOURCE"
  cp /share/in/kernel.config .config
  make ARCH=arm64 olddefconfig > /dev/null
  cmp .config /share/in/kernel.config
  start=$(date +%s)
  make ARCH=arm64 -j"$(nproc)" Image > /share/out/kernel-build-$run.log 2>&1 || { tail -40 /share/out/kernel-build-$run.log; exit 1; }
  echo "kernel: built in $(( $(date +%s) - start )) s"
  cp arch/arm64/boot/Image "/share/out/Image.$run"
  make -s ARCH=arm64 kernelrelease > "/share/out/kernelrelease.$run"
  gcc --version | head -1 > "/share/out/compiler.$run"
  sha256sum "/share/out/Image.$run"
  ;;
rootfs)
  root=/work/root
  rm -rf "$root" /work/jdk /work/mini
  mkdir -p "$root"/bin "$root"/sbin "$root"/lib "$root"/opt/probe "$root"/dev "$root"/proc "$root"/sys "$root"/tmp /work/jdk /work/mini
  gcc -static -Os -s -Wall -Werror -o "$root/sbin/init" /share/in/init.c
  gcc -static -Os -s -Wall -Werror -o "$root/sbin/vscan" /share/in/vscan.c
  tar -xzf /share/in/alpine-minirootfs.tar.gz -C /work/mini
  cp /work/mini/bin/busybox "$root/bin/busybox"
  cp /work/mini/lib/ld-musl-aarch64.so.1 "$root/lib/"
  ln -s ld-musl-aarch64.so.1 "$root/lib/libc.musl-aarch64.so.1"
  for applet in sh setsid sleep dmesg; do ln -s busybox "$root/bin/$applet"; done
  tar -xzf /share/in/temurin-jdk.tar.gz -C /work/jdk --strip-components=1
  /work/jdk/bin/jlink --add-modules java.base --strip-debug --no-header-files --no-man-pages \
    --generate-cds-archive --output "$root/opt/jre"
  /work/jdk/bin/javac --release 21 -d "$root/opt/probe" /share/in/Probe.java
  for file in "$root/opt/jre/bin/java" "$root/opt/jre/lib/server/libjvm.so"; do
    echo "needs $file:"; LD_TRACE_LOADED_OBJECTS=1 /lib/ld-musl-aarch64.so.1 --list "$file" || true
  done
  find "$root" -exec touch -h -d @0 {} +
  mksquashfs "$root" "/share/out/root.$run.img" -noappend -comp zstd -all-root -no-xattrs -quiet
  du -sk "$root" "$root/opt/jre"
  sha256sum "/share/out/root.$run.img"
  ;;
*)
  echo "unknown step $step"
  exit 2
  ;;
esac
echo "build: $step $run done"

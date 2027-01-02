"""Host-side image steps that need no Linux tools: the boot kernel, and the build environment's initramfs."""
import gzip
import io
from pathlib import Path
import stat
import struct
import tarfile
import zlib

import fetch

ALPINE_KERNEL = "7.3.11-0-virt"
BUILD_MODULES = [
    "kernel/net/packet/af_packet.ko.gz", "kernel/net/core/failover.ko.gz", "kernel/drivers/net/net_failover.ko.gz", "kernel/drivers/net/virtio_net.ko.gz",
    "kernel/drivers/block/virtio_blk.ko.gz", "kernel/lib/crc/crc16.ko.gz", "kernel/fs/mbcache.ko.gz",
    "kernel/fs/jbd2/jbd2.ko.gz", "kernel/fs/ext4/ext4.ko.gz", "kernel/fs/fuse/fuse.ko.gz", "kernel/fs/fuse/virtiofs.ko.gz",
]


class Cpio:
    """A deterministic newc archive: every entry owned by root with time 0."""

    def __init__(self):
        self.out = io.BytesIO()
        self.inode = 1
        self.names = set()

    def _entry(self, name, mode, data=b""):
        if name in self.names:
            raise ValueError(f"Duplicate {name}")
        self.names.add(name)
        encoded = name.encode() + b"\0"
        fields = [self.inode, mode, 0, 0, 2 if stat.S_ISDIR(mode) else 1, 0, len(data), 0, 0, 0, 0, len(encoded), 0]
        self.inode += 1
        self.out.write(b"070701" + b"".join(b"%08X" % field for field in fields) + encoded)
        self._pad()
        self.out.write(data)
        self._pad()

    def _pad(self):
        self.out.write(b"\0" * (-self.out.tell() % 4))

    def directory(self, name, mode=0o755):
        self._entry(name, stat.S_IFDIR | mode)

    def file(self, name, data, mode=0o644):
        self._entry(name, stat.S_IFREG | mode, data)

    def symlink(self, name, target):
        self._entry(name, stat.S_IFLNK | 0o777, target.encode())

    def finish(self):
        self.inode = 0
        self._entry("TRAILER!!!", 0)
        return self.out.getvalue()


def parse_cpio(data):
    """Entries of a newc archive as (name, mode, data), for tests and checks."""
    entries, at = [], 0
    while True:
        if data[at:at + 6] != b"070701":
            raise ValueError("Bad cpio magic")
        fields = [int(data[at + 6 + 8 * i:at + 14 + 8 * i], 16) for i in range(13)]
        size, name_size = fields[6], fields[11]
        at += 110
        name = data[at:at + name_size - 1].decode()
        at += name_size + (-(110 + name_size) % 4)
        body = data[at:at + size]
        at += size + (-size % 4)
        if name == "TRAILER!!!":
            return entries
        entries.append((name, fields[1], body))


def zboot_payload(image):
    """The kernel inside an arm64 EFI zboot image, which Virtualization.framework cannot boot directly."""
    if image[:2] != b"MZ" or image[4:8] != b"zimg":
        raise ValueError("Not an EFI zboot image")
    offset, size = struct.unpack("<II", image[8:16])
    kind = image[0x18:0x20].rstrip(b"\0")
    if kind != b"gzip":
        raise ValueError(f"Unsupported zboot compression {kind!r}")
    kernel = zlib.decompressobj(31).decompress(image[offset:offset + size])
    if kernel[0x38:0x3C] != b"ARM\x64":
        raise ValueError("Payload is not an arm64 Image")
    return kernel


def alpine_package(paths):
    _, data = fetch.verify_apk(paths["alpine-linux-virt"], fetch.BUILD / "apk-keys")
    return tarfile.open(fileobj=io.BytesIO(zlib.decompress(data, 31)))


BUILD_INIT = r"""#!/bin/sh
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
mount -t proc proc /proc
mount -t sysfs sysfs /sys
mount -t devtmpfs dev /dev
mkdir -p /dev/pts /dev/shm /share /work
mount -t devpts devpts /dev/pts
mount -t tmpfs tmpfs /dev/shm
for module in $(cat /etc/build-modules); do insmod "$module" || echo "init: insmod $module failed"; done
ip link set lo up
ip link set eth0 up
udhcpc -i eth0 -q -n -s /etc/udhcpc.sh || echo "init: no DHCP lease"
mount -t virtiofs share /share || echo "init: no share"
if [ -x /share/job.sh ]; then
  /share/job.sh
  echo "init: job exited $?"
fi
sync
poweroff -f
"""

UDHCPC = r"""#!/bin/sh
case "$1" in
  bound|renew)
    ip addr flush dev "$interface"
    ip addr add "$ip/${mask:-24}" dev "$interface"
    [ -n "$router" ] && ip route add default via "${router%% *}" dev "$interface"
    : > /etc/resolv.conf
    for server in $dns; do echo "nameserver $server" >> /etc/resolv.conf; done
    ;;
esac
"""


def build_environment(paths, out):
    """Writes the Alpine boot kernel and an initramfs of minirootfs, block, network and virtiofs modules, and /init."""
    out.mkdir(parents=True, exist_ok=True)
    package = alpine_package(paths)
    (out / "alpine-Image").write_bytes(zboot_payload(package.extractfile("boot/vmlinuz-virt").read()))
    archive = Cpio()
    seen = set()
    with tarfile.open(paths["alpine-minirootfs"]) as rootfs:
        for entry in rootfs:
            name = entry.name.removeprefix("./").rstrip("/")
            if not name or name in seen:
                continue
            seen.add(name)
            if entry.isdir():
                archive.directory(name, entry.mode & 0o7777)
            elif entry.issym():
                archive.symlink(name, entry.linkname)
            elif entry.isfile():
                archive.file(name, rootfs.extractfile(entry).read(), entry.mode & 0o7777)
            elif entry.islnk():
                archive.file(name, rootfs.extractfile(entry).read(), entry.mode & 0o7777)
    modules = []
    for directory in ["lib/modules", f"lib/modules/{ALPINE_KERNEL}"]:
        if directory not in seen:
            archive.directory(directory)
            seen.add(directory)
    for module in BUILD_MODULES:
        target = f"lib/modules/{ALPINE_KERNEL}/{Path(module).name.removesuffix('.gz')}"
        raw = package.extractfile(f"lib/modules/{ALPINE_KERNEL}/{module}").read()
        archive.file(target, gzip.decompress(raw))
        modules.append("/" + target)
    archive.file("etc/build-modules", ("\n".join(modules) + "\n").encode())
    archive.file("etc/udhcpc.sh", UDHCPC.encode(), 0o755)
    archive.file("init", BUILD_INIT.encode(), 0o755)
    (out / "build-initramfs.cpio").write_bytes(archive.finish())

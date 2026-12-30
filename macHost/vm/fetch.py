"""Download the pinned inputs and verify them before anything reads them."""
import hashlib
import io
import json
from pathlib import Path
import subprocess
import tarfile
import tempfile
import urllib.request
import zlib

ROOT = Path(__file__).resolve().parent
BUILD = ROOT / "build"
DOWNLOADS = BUILD / "downloads"
PINS = ROOT / "pins.json"


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def pins():
    return json.loads(PINS.read_text())


def location(name, url):
    return DOWNLOADS / name / url.rsplit("/", 1)[1].replace("%2B", "+")


def download(url, target):
    target.parent.mkdir(parents=True, exist_ok=True)
    partial = target.with_name(target.name + ".part")
    with urllib.request.urlopen(url, timeout=120) as response, open(partial, "wb") as file:
        while block := response.read(1 << 20):
            file.write(block)
    partial.rename(target)


def gzip_members(data):
    """The compressed bytes of each gzip member, in order, as an Alpine package concatenates them."""
    members = []
    at = 0
    while at < len(data):
        stream = zlib.decompressobj(31)
        stream.decompress(data[at:])
        if not stream.eof:
            raise ValueError("Truncated gzip member")
        used = len(data) - at - len(stream.unused_data)
        members.append(data[at:at + used])
        at += used
    return members


def tar_files(member):
    with tarfile.open(fileobj=io.BytesIO(zlib.decompress(member, 31))) as archive:
        return {entry.name: archive.extractfile(entry).read() for entry in archive if entry.isfile()}


def package_info(text):
    info = {}
    for line in text.splitlines():
        if " = " in line and not line.startswith("#"):
            key, value = line.split(" = ", 1)
            info.setdefault(key, value)
    return info


def verify_apk(path, keys):
    """Checks the package's RSA signature over its control part with one of keys, then its data hash."""
    members = gzip_members(path.read_bytes())
    if len(members) != 3:
        raise ValueError(f"Expected 3 gzip members, found {len(members)}")
    signatures = tar_files(members[0])
    if len(signatures) != 1:
        raise ValueError("Expected one signature")
    (name, signature), = signatures.items()
    prefix, digest = (".SIGN.RSA256.", "-sha256") if name.startswith(".SIGN.RSA256.") else (".SIGN.RSA.", "-sha1")
    if not name.startswith(prefix):
        raise ValueError(f"Unknown signature {name}")
    key = keys / name[len(prefix):]
    if not key.is_file():
        raise ValueError(f"No trusted key {key.name}")
    with tempfile.TemporaryDirectory(dir=BUILD) as work:
        signed = Path(work) / "control"
        signed.write_bytes(members[1])
        (Path(work) / "sig").write_bytes(signature)
        subprocess.run(["openssl", "dgst", digest, "-verify", key, "-signature", Path(work) / "sig", signed],
                       check=True, stdout=subprocess.DEVNULL)
    info = package_info(tar_files(members[1])[".PKGINFO"].decode())
    if hashlib.sha256(members[2]).hexdigest() != info["datahash"]:
        raise ValueError("Data hash mismatch")
    return info, members[2]


def apk_keys(rootfs):
    keys = BUILD / "apk-keys"
    with tarfile.open(rootfs) as archive:
        expected = {Path(entry.name).name: archive.extractfile(entry).read() for entry in archive
                    if entry.isfile() and entry.name.startswith("./etc/apk/keys/")}
    if not expected:
        raise ValueError("No APK keys in the pinned minirootfs")
    if keys.is_dir() and {path.name for path in keys.iterdir()} == expected.keys() and all(
            (keys / name).is_file() and (keys / name).read_bytes() == value for name, value in expected.items()):
        return keys
    with tempfile.TemporaryDirectory(dir=BUILD) as directory:
        staged = Path(directory) / "keys"
        staged.mkdir()
        for name, value in expected.items():
            (staged / name).write_bytes(value)
        if keys.exists():
            keys.rename(Path(directory) / "incomplete")
        staged.rename(keys)
    return keys


def fetch(offline=False):
    """Downloads every pin that is missing and checks it. Returns the verified paths by name."""
    paths = {}
    for name, pin in pins().items():
        target = location(name, pin["url"])
        if not target.is_file():
            if offline:
                raise FileNotFoundError(target)
            print("download", pin["url"], flush=True)
            download(pin["url"], target)
        actual = sha256(target)
        if pin["sha256"] is not None and actual != pin["sha256"]:
            raise ValueError(f"{name}: SHA-256 {actual} is not the pin {pin['sha256']}")
        paths[name] = target
        print(name, actual)
    keys = apk_keys(paths["alpine-minirootfs"])
    info, _ = verify_apk(paths["alpine-linux-virt"], keys)
    print("alpine-linux-virt signed", info["pkgname"], info["pkgver"])
    if pins()["alpine-linux-virt"]["sha256"] is None:
        raise ValueError(f"Pin alpine-linux-virt to {sha256(paths['alpine-linux-virt'])} after checking its signature")
    return paths


if __name__ == "__main__":
    fetch()

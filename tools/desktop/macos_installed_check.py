#!/usr/bin/env python3
"""File checks on a running Renkan for tools/desktop/macos-installed-check.sh.

  holder LOCK          Prints the PID of the process that holds a record lock on the file LOCK, or "none" when no
                       process does. Takes no lock itself.
  copy-running DB OUT  Copies the SQLite database DB, which a running app may write, to OUT as a plain file. Exits 0
                       when the copy saw no commit, and 3 when it may have, so that the caller copies again.
  manifest DIR         Prints every entry under the folder DIR with its type, mode, size, modification time and, for a
                       file, the SHA-256 of its content, or "absent" when DIR does not exist. Fails when DIR is a link.

Any other failure exits 2.
"""

import fcntl
import hashlib
import os
import shutil
import stat
import struct
import sys
from pathlib import Path


class NotConsistent(Exception):
    pass


# struct flock on macOS: l_start, l_len, l_pid, l_type, l_whence.
_FLOCK = "qqihh"


def holder(lock):
    """The PID of a process whose record lock on LOCK conflicts with an exclusive lock on the whole file, or None.

    Java's FileChannel.tryLock takes a POSIX record lock with fcntl, so F_GETLK reports it and its owner without
    taking a lock that could beat the app's own single tryLock. F_GETLK ignores this process's own locks."""
    with open(lock, "rb") as file:
        answer = fcntl.fcntl(file.fileno(), fcntl.F_GETLK, struct.pack(_FLOCK, 0, 0, 0, fcntl.F_WRLCK, os.SEEK_SET))
    _, _, pid, kind, _ = struct.unpack(_FLOCK, answer)
    return None if kind == fcntl.F_UNLCK else pid


def change_counter(path):
    with open(path, "rb") as file:
        header = file.read(28)
    return int.from_bytes(header[24:28], "big") if len(header) == 28 else None


def copy_running(db, out):
    """Copies DB without SQLite's locks: a connection would take a shared lock, and the app's writes give up at once on
    a lock because it sets no busy timeout. In rollback journal mode a commit writes a journal before it changes the
    file and raises the change counter, so a copy with no journal before or after it and one counter throughout saw
    no commit. A transaction that spills pages during the copy and then rolls back leaves neither, so the caller also
    checks the library itself once the app has closed it."""
    db = Path(db)
    if Path(f"{db}-wal").exists():
        raise OSError(f"{db.name} is in WAL mode, so a copy of it alone is not the library")
    journal = Path(f"{db}-journal")
    if journal.exists():
        raise NotConsistent()
    counter = change_counter(db)
    shutil.copyfile(db, out)
    if counter is None or journal.exists() or change_counter(db) != counter or change_counter(out) != counter:
        raise NotConsistent()


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def manifest(folder):
    """One line per entry under FOLDER, FOLDER itself first, sorted by path. Fails when FOLDER or anything under it
    is a link: Renkan opens and writes what a link leads to, which the list would miss. Links among FOLDER's parents
    need no check, because the system follows them to the folder Renkan opens too."""
    root = Path(folder)
    try:
        status = root.lstat()
    except FileNotFoundError:
        return ["absent"]
    if stat.S_ISLNK(status.st_mode):
        raise OSError(f"{root} is a link to {os.readlink(root)}. Renkan would open the folder it leads to, which this "
                      "check does not list; run it without the link")
    lines = []
    pending = [root]
    while pending:
        path = pending.pop()
        status = path.lstat()
        name = "." if path == root else path.relative_to(root).as_posix()
        line = f"{name!r} mode={stat.filemode(status.st_mode)} mtime_ns={status.st_mtime_ns}"
        if stat.S_ISDIR(status.st_mode):
            pending.extend(sorted(path.iterdir()))
        elif stat.S_ISREG(status.st_mode):
            line += f" size={status.st_size} sha256={sha256(path)}"
        elif stat.S_ISLNK(status.st_mode):
            raise OSError(f"{path} is a link to {os.readlink(path)}. Renkan would read and write what it leads to, "
                          "which this check does not list; run it without the link")
        lines.append(line)
    return sorted(lines)


def main(argv):
    commands = {"holder": 1, "copy-running": 2, "manifest": 1}
    if len(argv) < 2 or commands.get(argv[1]) != len(argv) - 2:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        if argv[1] == "holder":
            found = holder(argv[2])
            print("none" if found is None else found)
        elif argv[1] == "manifest":
            print("\n".join(manifest(argv[2])))
        else:
            copy_running(argv[2], argv[3])
        return 0
    except NotConsistent:
        return 3
    except OSError as failure:
        print(f"{argv[1]}: {failure}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))

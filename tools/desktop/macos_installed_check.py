#!/usr/bin/env python3
"""File checks on a running Renkan for tools/desktop/macos-installed-check.sh.

  held LOCK            Exits 0 while another process holds a lock on the file LOCK, 1 while none does.
  copy-running DB OUT  Copies the SQLite database DB, which a running app may write, to OUT as a plain file. Exits 0
                       when the copy saw no commit, and 3 when it may have, so that the caller copies again.

Any other failure exits 2.
"""

import errno
import fcntl
import shutil
import sys
from pathlib import Path


class NotConsistent(Exception):
    pass


def held(lock):
    # Java's FileChannel.tryLock on macOS takes a POSIX record lock with fcntl, as lockf does, so the two conflict.
    # Record locks belong to a process, so this process's own test lock never hides another one.
    with open(lock, "r+b") as file:
        try:
            fcntl.lockf(file, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as failure:
            if failure.errno in (errno.EACCES, errno.EAGAIN):
                return True
            raise
        fcntl.lockf(file, fcntl.LOCK_UN)
        return False


def change_counter(path):
    with open(path, "rb") as file:
        header = file.read(28)
    return int.from_bytes(header[24:28], "big") if len(header) == 28 else None


def copy_running(db, out):
    """Copies DB without SQLite's locks: a connection would take a shared lock, and the app's writes give up at once on
    a lock because it sets no busy timeout. In rollback journal mode a commit writes a journal before it changes the
    file and raises the change counter, so a copy with no journal before or after it and one counter throughout saw
    no commit."""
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


def main(argv):
    commands = {"held": 1, "copy-running": 2}
    if len(argv) < 2 or commands.get(argv[1]) != len(argv) - 2:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        if argv[1] == "held":
            return 0 if held(argv[2]) else 1
        copy_running(argv[2], argv[3])
        return 0
    except NotConsistent:
        return 3
    except OSError as failure:
        print(f"{argv[1]}: {failure}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))

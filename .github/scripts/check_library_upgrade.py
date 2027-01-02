#!/usr/bin/env python3
"""Checks a Renkan library that an installed app opened, for the Windows upgrade workflow.

  snapshot DB OUT                 Reads DB without changing it and writes what it holds to OUT as JSON.
  seed SEED                       Checks that SEED was taken from the frozen version 23 library: schema version 23,
                                  Renkan's, sound, and with exactly as many rows in each table as that library.
  fresh FRESH                     Checks a library the app created: the current schema version, sound.
  upgraded SEED AFTER FRESH       Checks that the app upgraded the library SEED was taken from: SEED passes the
                                  seed check, AFTER has the current schema version, the same tables and indexes
                                  as the app's own new library FRESH, is sound, and holds every row of SEED.
  unchanged BEFORE AFTER          Checks that AFTER holds exactly the tables and rows BEFORE held.
  settled DB DATA                 Checks that DB, a copy of the library in the folder DATA, is in the state the app's
                                  reconciliation of downloads leaves it in. Exits with 4 while it is not.

The current schema version is LibrarySchema.VERSION in the source this script was checked out with.
"""

import json
import re
import sqlite3
import stat
import sys
import uuid
from pathlib import Path

SCHEMA_SOURCE = Path(__file__).resolve().parents[2] / "shared/src/commonMain/kotlin/app/renkan/library/storage/LibrarySchema.kt"

# The schema version of LibraryMigrationTest's frozen library, which :shared:writeLibraryUpgradeFixture writes.
SEED_VERSION = 23

# The rows in each table of that frozen library, and no rows in any other table, so that an upgrade of an empty,
# unrelated or partial file cannot pass as an upgrade of it. Update it with the fixture.
SEED_ROWS = {
    "catalog_choice": 1, "catalog_package": 1, "catalog_source": 1, "catalog_source_mirror": 1, "category": 2,
    "chapter": 7, "chapter_bookmark": 1, "chapter_completion": 4, "device_setting": 4, "disconnected_remote_edition": 1,
    "disconnected_saved_search": 1, "download_request": 2, "download_rule": 1, "edition": 11, "edition_category": 4,
    "extension_probe": 1, "extension_version": 2, "import_collection": 2, "import_commit": 4, "import_receipt": 4,
    "import_receipt_count": 5, "import_receipt_group": 3, "imported_category": 2, "imported_chapter": 1,
    "imported_edition": 8, "imported_edition_category": 1, "imported_saved_search": 7, "imported_source": 10,
    "local_file_binding": 4, "manifest_revision": 3, "offline_copy": 3, "offline_page": 2, "page": 5,
    "reading_history": 1, "reading_progress": 4, "remote_chapter": 2, "remote_chapter_group": 2, "remote_edition": 1,
    "repository_approved_origin": 1, "saved_search": 1, "saved_search_filter": 1, "saved_search_filter_step": 1,
    "series": 10, "source_instance": 2, "source_origin": 1, "source_repository": 1,
}

# Tables the app settles against the files it finds whenever its window shows, with the columns it may change on a row
# it keeps. OfflineStore.reconcile deletes the pages of downloads whose files are missing and forgets downloads that
# were being deleted. SqlOfflineCopies then sets a kept download's state, account and eligibility again by the pages
# it has left. Rows may go, but none may appear, and no other column of a kept row may change.
SETTLED_AT_LAUNCH = {
    "offline_copy": {"state", "account_token", "eligible_since"},
    "offline_page": set(),
}

# Table and index structure, as LibraryMigrationTest's schemaOf compares it.
SCHEMA_SQL = (
    """
    SELECT t.name || ' strict=' || t.strict || ': ' || group_concat(c.name || ' ' || c.type || ' notnull=' || c."notnull" || ' pk=' || c.pk, ', ')
    FROM pragma_table_list t JOIN pragma_table_info(t.name) c
    WHERE t.schema = 'main' AND t.type = 'table' AND t.name NOT LIKE 'sqlite_%'
    GROUP BY t.name ORDER BY t.name
    """,
    """
    SELECT m.name || ' on ' || m.tbl_name || ' unique=' || l."unique" || ': ' || group_concat(i.name, ', ')
    FROM sqlite_schema m JOIN pragma_index_list(m.tbl_name) l ON l.name = m.name JOIN pragma_index_info(m.name) i
    WHERE m.type = 'index' GROUP BY m.name ORDER BY m.name
    """,
)


class CheckFailed(Exception):
    pass


def current_version():
    found = re.search(r"const val VERSION = (\d+)", SCHEMA_SOURCE.read_text(encoding="utf-8"))
    if not found:
        raise CheckFailed(f"No VERSION in {SCHEMA_SOURCE.name}")
    return int(found.group(1))


def plain(value):
    return {"blob": value.hex()} if isinstance(value, bytes) else value


def snapshot(db, out):
    # STRICT tables and pragma_table_list need SQLite 3.37.
    if sqlite3.sqlite_version_info < (3, 37, 0):
        raise CheckFailed(f"SQLite {sqlite3.sqlite_version} cannot read a Renkan library; 3.37 or later is needed")
    path = Path(db).resolve(strict=True)
    connection = sqlite3.connect(f"{path.as_uri()}?mode=ro", uri=True)
    try:
        one = lambda sql: connection.execute(sql).fetchone()[0]
        texts = lambda sql: [row[0] for row in connection.execute(sql)]
        tables = {}
        for table in texts("SELECT name FROM sqlite_schema WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name"):
            columns = [row[1] for row in connection.execute(f'PRAGMA table_info("{table}")')]
            keys = [row[1] for row in sorted(connection.execute(f'PRAGMA table_info("{table}")'), key=lambda row: row[5]) if row[5] > 0]
            rows = [[plain(value) for value in row] for row in connection.execute(f'SELECT * FROM "{table}"')]
            tables[table] = {"columns": columns, "keys": keys, "rows": sorted(rows, key=json.dumps)}
        state = {
            "user_version": one("PRAGMA user_version"),
            "application_id": one("PRAGMA application_id"),
            "schema": [line for sql in SCHEMA_SQL for line in texts(sql)],
            "integrity": texts("PRAGMA integrity_check"),
            "broken_references": [f"{row[0]} row {row[1]} -> {row[2]}" for row in connection.execute("PRAGMA foreign_key_check")],
            "tables": tables,
        }
    finally:
        connection.close()
    Path(out).write_text(json.dumps(state, indent=1, ensure_ascii=False), encoding="utf-8")
    filled = sum(1 for table in tables.values() if table["rows"])
    print(f"{path.name}: schema version {state['user_version']}, {len(tables)} tables, {filled} with rows, "
          f"{sum(len(table['rows']) for table in tables.values())} rows")


def load(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def check_sound(state, version, name):
    problems = []
    if state["user_version"] != version:
        problems.append(f"{name} has schema version {state['user_version']}, not {version}")
    if state["application_id"] != 0x524E4B4E:
        problems.append(f"{name} has application ID {state['application_id']:#x}, not Renkan's")
    if state["integrity"] != ["ok"]:
        problems.append(f"{name} fails SQLite's integrity check: {state['integrity']}")
    if state["broken_references"]:
        problems.append(f"{name} has broken references: {state['broken_references']}")
    return problems


def column(table, name):
    return [row[table["columns"].index(name)] for row in table["rows"]] if name in table["columns"] else []


def seed_problems(seed):
    """What makes SEED other than the frozen version 23 library: its version, owner or soundness, a table with another
    number of rows than that library's, or a missing download case: a kept download with a page, a kept one without,
    and one being deleted with a page."""
    problems = check_sound(seed, SEED_VERSION, "The seed")
    tables = seed["tables"]
    counts = {name: len(table["rows"]) for name, table in tables.items() if table["rows"]}
    for name in sorted(set(SEED_ROWS) | set(counts)):
        if counts.get(name, 0) != SEED_ROWS.get(name, 0):
            problems.append(f"The seed has {counts.get(name, 0)} rows in {name}, "
                            f"not the {SEED_ROWS.get(name, 0)} the frozen version {SEED_VERSION} library holds")
    copies = tables.get("offline_copy", {"columns": [], "rows": []})
    states = dict(zip(column(copies, "id"), column(copies, "state")))
    paged = set(column(tables.get("offline_page", {"columns": [], "rows": []}), "copy_id"))
    kept = {copy for copy, state in states.items() if state != "releasing"}
    if not kept & paged:
        problems.append("The seed has no kept download with a page")
    if not kept - paged:
        problems.append("The seed has no kept download without pages")
    if not (set(states) - kept) & paged:
        problems.append("The seed has no download being deleted with a page")
    return problems


def seed(path):
    state = load(path)
    report(seed_problems(state), f"The seed is a version {SEED_VERSION} Renkan library with "
                                 f"{sum(len(table['rows']) for table in state['tables'].values())} rows and every download case")


def fresh(path):
    state = load(path)
    problems = check_sound(state, current_version(), "The new library")
    if not state["schema"]:
        problems.append("The new library has no tables")
    report(problems, f"The app created a library with schema version {state['user_version']}")


def projected(table, columns):
    """The rows of [table] restricted to [columns], so that a column a migration added does not count as a change."""
    indexes = [table["columns"].index(column) for column in columns]
    return [[row[i] for i in indexes] for row in table["rows"]]


def settled_problems(name, columns, keys, before_rows, after_rows, changeable):
    """What is wrong with the rows of a table the app settles: a row that appeared, or a kept row whose fixed columns changed."""
    key_columns = keys or columns
    key = lambda row: json.dumps([row[columns.index(column)] for column in key_columns])
    before = {key(row): row for row in before_rows}
    problems = []
    for row in after_rows:
        earlier = before.get(key(row))
        if earlier is None:
            problems.append(f"A row appeared in {name}: {row}")
            continue
        changed = [column for i, column in enumerate(columns) if row[i] != earlier[i] and column not in changeable]
        if changed:
            problems.append(f"Row {key(row)} of {name} changed {changed}: {earlier} became {row}")
    return problems


def lost_downloads(before, after_rows):
    """The downloads in the offline_copy rows BEFORE that were not being deleted and are not in AFTER_ROWS, which hold
    the same columns. OfflineStore.reconcile forgets only downloads that were being deleted."""
    ids, states = column(before, "id"), column(before, "state")
    after_ids = {row[before["columns"].index("id")] for row in after_rows}
    return [f"Download {copy}, which was not being deleted, is gone from offline_copy"
            for copy, state in zip(ids, states) if state != "releasing" and copy not in after_ids]


def upgraded(seed_path, after_path, fresh_path):
    seed, after, new = load(seed_path), load(after_path), load(fresh_path)
    version = current_version()
    problems = seed_problems(seed) + check_sound(after, version, "The upgraded library")
    if after["schema"] != new["schema"]:
        missing = [line for line in new["schema"] if line not in after["schema"]]
        extra = [line for line in after["schema"] if line not in new["schema"]]
        problems.append(f"The upgraded library's tables differ from a new library's. Missing: {missing}. Not in a new library: {extra}")
    kept = changed = 0
    for name, table in seed["tables"].items():
        later = after["tables"].get(name)
        if later is None:
            problems.append(f"Table {name} is gone")
            continue
        lost_columns = [column for column in table["columns"] if column not in later["columns"]]
        if lost_columns:
            problems.append(f"Table {name} lost columns {lost_columns}")
            continue
        before_rows, after_rows = table["rows"], projected(later, table["columns"])
        if name in SETTLED_AT_LAUNCH:
            problems += settled_problems(name, table["columns"], table["keys"], before_rows, after_rows, SETTLED_AT_LAUNCH[name])
            if name == "offline_copy":
                problems += lost_downloads(table, after_rows)
            if after_rows != before_rows:
                changed += 1
                print(f"{name}: {len(before_rows)} rows before, {len(after_rows)} after, settled by the app at launch")
        elif after_rows != before_rows:
            lost = [row for row in before_rows if row not in after_rows]
            added = [row for row in after_rows if row not in before_rows]
            problems.append(f"Rows of {name} changed. Lost: {lost}. Added: {added}")
        else:
            kept += len(before_rows)
    report(problems, f"The library was upgraded from schema version {seed['user_version']} to {after['user_version']}, "
                     f"keeping all {kept} rows of the tables the app does not settle at launch; {changed} settled tables changed")


def unchanged(before_path, after_path):
    before, after = load(before_path), load(after_path)
    problems = [f"The {key.replace('_', ' ')} changed" for key in ("user_version", "application_id", "schema") if before[key] != after[key]]
    problems += [f"Rows of {name} changed" for name in sorted(set(before["tables"]) | set(after["tables"]))
                 if before["tables"].get(name) != after["tables"].get(name)]
    report(problems, f"The library holds the same {sum(len(table['rows']) for table in after['tables'].values())} rows as before")


class NotSettled(Exception):
    pass


def is_copy_id(name):
    try:
        return str(uuid.UUID(name)) == name
    except ValueError:
        return False


def regular_size(path):
    """The size of the regular file at PATH, or None when it is missing, a link or not a file, including when the app
    deletes it while it is read, which only means the downloads have yet to settle."""
    try:
        status = path.lstat()
    except FileNotFoundError:
        return None
    return status.st_size if stat.S_ISREG(status.st_mode) else None


def settled_state_problems(db, data):
    """What OfflineStore.reconcile has yet to settle in the library DB for the downloads in DATA/offline."""
    offline = Path(data) / "offline"
    connection = sqlite3.connect(f"{Path(db).resolve(strict=True).as_uri()}?mode=ro", uri=True)
    try:
        states = dict(connection.execute("SELECT id, state FROM offline_copy"))
        pages = connection.execute(
            """
            SELECT o.copy_id, p.ordinal, o.byte_count FROM offline_page o
            JOIN offline_copy c ON c.id = o.copy_id JOIN page p ON p.id = o.page_id
            WHERE c.state <> 'releasing' ORDER BY o.copy_id, p.ordinal
            """
        ).fetchall()
    finally:
        connection.close()
    problems = [f"Download {copy} is still being deleted" for copy, state in sorted(states.items()) if state == "releasing"]
    kept = {}
    for copy, ordinal, size in pages:
        kept.setdefault(copy, {})[str(ordinal)] = size
        found = regular_size(offline / copy / str(ordinal))
        if found is None:
            problems.append(f"Page {ordinal} of download {copy} has no file")
        elif found != size:
            problems.append(f"Page {ordinal} of download {copy} has {found} bytes, not {size}")
    if offline.is_dir():
        for entry in sorted(offline.iterdir()):
            if not is_copy_id(entry.name):
                continue
            if states.get(entry.name) in (None, "releasing") or not entry.is_dir() or entry.is_symlink():
                problems.append(f"{entry.name} in offline is not a kept download's folder")
                continue
            names = kept.get(entry.name, {})
            try:
                entries = sorted(entry.iterdir())
            except FileNotFoundError:
                problems.append(f"{entry.name} in offline went away while it was read")
                continue
            for page in entries:
                if page.name not in names or regular_size(page) != names[page.name]:
                    problems.append(f"{entry.name}/{page.name} in offline is not a kept page")
    return problems


def settled(db, data):
    problems = settled_state_problems(db, data)
    if problems:
        raise NotSettled("\n".join(problems))
    print("The downloads are settled: every kept page has its file and nothing is left to delete")


def report(problems, success):
    if problems:
        raise CheckFailed("\n".join(problems))
    print(success)


def main(argv):
    commands = {"snapshot": (snapshot, 2), "seed": (seed, 1), "fresh": (fresh, 1), "upgraded": (upgraded, 3), "unchanged": (unchanged, 2), "settled": (settled, 2)}
    if len(argv) < 2 or argv[1] not in commands or len(argv) - 2 != commands[argv[1]][1]:
        print(__doc__, file=sys.stderr)
        return 2
    command, _ = commands[argv[1]]
    try:
        command(*argv[2:])
    except NotSettled as waiting:
        for problem in str(waiting).splitlines():
            print(f"Not settled yet: {problem}")
        return 4
    except (CheckFailed, OSError, sqlite3.Error) as failure:
        for problem in str(failure).splitlines():
            print(f"::error::{problem}")
        return 1
    return 0


if __name__ == "__main__":
    # A Windows runner's pipes default to its ANSI code page, which cannot show every title.
    sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")
    sys.exit(main(sys.argv))

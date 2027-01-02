import html
import os
import platform


def cell(value):
    return html.escape(" ".join(value.splitlines())).replace("|", "&#124;")


def run(suite, report):
    rows = []
    try:
        code, log = suite.launch("normal")
        print(log, flush=True)
        ready = not code and "fresh=true" in log.splitlines() and "active=0 exit=0" in log
        enclosing = next((line for line in log.splitlines() if line.startswith("enclosing job=")), "")
        if not ready:
            rows.append(("LPAC startup", "FAIL", f"{enclosing} launcher exit {code}. {log[-400:]}"))
            rows.append(("Suite", "UNVERIFIED", "Stopped before fixtures because LPAC startup failed"))
            return 1
        rows.append(("LPAC startup", "PASS", f"{enclosing}, fresh JVM, job empty"))
        return suite.main()
    except BaseException as error:
        if rows:
            failure = ("Suite", "FAIL", repr(error))
            if failure not in suite.results:
                rows.append(failure)
        else:
            rows.append(("LPAC startup", "FAIL", repr(error)))
            rows.append(("Suite", "UNVERIFIED", "Stopped before fixtures"))
        raise
    finally:
        report.parent.mkdir(parents=True, exist_ok=True)
        with report.open("w", encoding="utf-8") as output:
            print("## Windows host probe (hosted CI)\n", file=output)
            print(f"Windows {platform.version()}, image {os.getenv('ImageVersion', 'unknown')}, "
                  f"commit `{os.getenv('GITHUB_SHA', 'unknown')}`\n", file=output)
            print("MEASURED records a complete observation. It does not establish a storage limit.\n", file=output)
            print("| Check | Result | Detail (control → AppContainer → LPAC) |", file=output)
            print("| --- | --- | --- |", file=output)
            for name, status, detail in rows + suite.results:
                print(f"| {cell(name)} | {status} | {cell(detail)} |", file=output)
            print("\n<!-- Windows host report complete -->", file=output)


if __name__ == "__main__":
    import suite

    raise SystemExit(run(suite, suite.ROOT / "results.md"))

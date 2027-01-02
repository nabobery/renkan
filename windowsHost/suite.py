import ctypes as c
from ctypes import wintypes as w
from contextlib import ExitStack, contextmanager
import os
from pathlib import Path
import re
import select
import shutil
import stat
import socket
import struct
import subprocess as sp
import sys
import tempfile
import time
import uuid

if sys.platform == "win32":
    import msvcrt
    import winreg

    K = c.WinDLL("kernel32", use_last_error=True)
    K.CreateEventW.restype = K.CreateNamedPipeW.restype = K.OpenProcess.restype = w.HANDLE
    K.CloseHandle.argtypes = [w.HANDLE]
    K.WaitForSingleObject.argtypes = [w.HANDLE, w.DWORD]

ROOT = Path(__file__).resolve().parents[1] / "build" / "windowsHost"
EXE = ROOT / "launcher.exe"
DUMP_SUFFIXES = (".dmp", ".mdmp", ".hdmp", ".dump", ".hprof", ".cab")
MAPPINGS = r"Software\Classes\Local Settings\Software\Microsoft\Windows\CurrentVersion\AppContainer\Mappings"
SOCKET_DENIED = ("SocketException:Permission denied", "SocketException:Permission denied: getsockopt",
                 "SocketException:Permission denied: socket")
CONNECT_TIMEOUT = ("SocketTimeoutException:Connect timed out", "ConnectException:Connection timed out: getsockopt")
DENIALS = {
    **dict.fromkeys("db page archive sibling backup secret temp diagnostic packages imageWrite".split(), ("denied",)),
    "inherited": ("win6",), "event": ("win5",), "pipe": ("win5",),
    "registry default": ("win5",),
    "clipboard": ("win5", "win232"), "preferences": ("win5",), "dns": ("unresolved",),
    "loopback": SOCKET_DENIED + CONNECT_TIMEOUT, "network": SOCKET_DENIED,
    "child": ("error=5,", "error=367,"),
}
EXPECTED = {
    "registry profile": "open", "HKLM version": "open", "HKLM code page": "open",
    "runtime": "open", "unicode": "true", "user.home": "true", "java.io.tmpdir": "true",
    "fresh": "true", "environment": "clean", "ErrorFile": "./hs_err_pid%p.log",
    "HeapDumpOnOutOfMemoryError": "false", "CreateCoredumpOnCrash": "false",
    "UsePerfData": "false", "DisableAttachMechanism": "true",
}
LOWERED_SOCKET = ("SocketException:Unrecognized Windows Sockets error: 5: socket",)
LOWERED_EXPECTED = {**EXPECTED, "registry profile": "win5", "HKLM version": "win5", "HKLM code page": "win5"}
LOWERED_KEYS = ("canary", "child canary", "HKLM SideBySide", "HKLM CurrentVersion", "HKLM Winlogon",
                "HKLM Environment", "HKCU Environment", "HKCU Desktop", "HKCU Classes")
LOWERED_HANDLES = re.compile(r"found=(\d+) cached=(-?\d+) closed=(\d+) skipped=(\d+) failed=(\d+) remaining=(\d+)")
SURVEY_ROOTS = ("HKLM\\SOFTWARE", "HKLM\\SYSTEM\\CurrentControlSet", "HKCU")
SURVEY_FIELDS = re.compile(r"attempted=(\d+) opened=(\d+) denied=(\d+) absent=(\d+) other=(\d+) "
                           r"enumErrors=(\d+) queryErrors=(\d+) unwalked=(\d+) truncated=(none|keys|time) ms=(\d+)")
SURVEY_LIST = re.compile(r"bytes=(\d+) truncated=(0|1) writeErrors=(\d+)")
SURVEY_LIMITS = "depth=4 keys=20000 ms=20000 per subtree"
SURVEY_DEPTH = 4
SURVEY_KEYS = 20000
SURVEY_LIST_BYTES = 900000
SURVEY_GROUP = re.compile(r"present=(\d+) readable=(\d+) errors=(\d+) of (\d+)")
SURVEY_TARGETS = {
    "HKCU Internet Settings": 1, "HKCU Environment": 1, "HKCU Volatile Environment": 1, "HKCU Protected Storage": 1,
    "HKCU Explorer history": 4, "HKCU browsers": 7, "HKCU saved sessions": 6, "HKCU identity": 4,
    "HKLM Winlogon": 1, "HKLM SAM": 1, "HKLM SECURITY": 1, "HKLM LSA": 1, "HKLM Environment": 1,
}
HKCU_STANDARD = ("AppEvents", "Console", "Control Panel", "Environment", "EUDC", "Keyboard Layout", "Network",
                 "Printers", "Software", "System", "Uninstall", "Volatile Environment")
HKCU_SOFTWARE_STANDARD = ("Classes", "Microsoft", "Policies", "RegisteredApplications", "Wow6432Node")
results = []


def row(name, passed, detail=""):
    results.append((name, "PASS" if passed else "FAIL", detail))


def handle(stack, value):
    if value in (None, c.c_void_p(-1).value):
        raise c.WinError(c.get_last_error())
    stack.callback(K.CloseHandle, value)
    return value


@contextmanager
def preferences(path=r"Software\JavaSoft\Prefs", label=None):
    created = w.DWORD()
    key = w.HKEY()
    registry = c.WinDLL("advapi32")
    status = registry.RegCreateKeyExW(w.HKEY(-2147483647), path, 0, None, 0, winreg.KEY_READ,
                                      None, c.byref(key), c.byref(created))
    if status:
        raise c.WinError(status)
    registry.RegCloseKey(key)
    try:
        yield
    finally:
        if label:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, path, 0, winreg.KEY_SET_VALUE) as current:
                try:
                    winreg.DeleteValue(current, label)
                except FileNotFoundError:
                    pass
        if created.value == 1:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, path) as current:
                empty = winreg.QueryInfoKey(current)[:2] == (0, 0)
            if empty:
                winreg.DeleteKey(winreg.HKEY_CURRENT_USER, path)


CLIPBOARD_UNAVAILABLE = []


@contextmanager
def clipboard(label):
    if os.environ.get("RENKAN_CLIPBOARD_FIXTURE") != "1":
        yield 0
        return
    user = c.WinDLL("user32", use_last_error=True)
    user.CreateWindowExW.restype = w.HWND
    user.SetClipboardData.restype = K.GlobalAlloc.restype = K.GlobalLock.restype = w.HANDLE

    def checked(result):
        if not result:
            raise c.WinError(c.get_last_error())
        return result

    fmt = checked(user.RegisterClipboardFormatW(label))
    owner = w.HWND(checked(user.CreateWindowExW(0, "STATIC", None, 0, 0, 0, 0, 0, w.HWND(-3), None, None, None)))
    try:
        busy = None if user.OpenClipboard(owner) else c.get_last_error()
        if busy is None:
            try:
                if not user.EmptyClipboard():
                    busy = c.get_last_error()
                else:
                    text = c.create_unicode_buffer(label)
                    memory = w.HANDLE(checked(K.GlobalAlloc(2, c.sizeof(text))))
                    try:
                        c.memmove(checked(K.GlobalLock(memory)), text, c.sizeof(text))
                        K.GlobalUnlock(memory)
                        checked(user.SetClipboardData(fmt, memory))
                    except BaseException:
                        K.GlobalFree(memory)
                        raise
            finally:
                checked(user.CloseClipboard())
        if busy is not None:
            CLIPBOARD_UNAVAILABLE.append(f"clipboard unavailable: win{busy}")
            yield 0
            return
        try:
            yield fmt
        finally:
            checked(user.OpenClipboard(owner))
            try:
                checked(user.EmptyClipboard())
            finally:
                checked(user.CloseClipboard())
    finally:
        checked(user.DestroyWindow(owner))


@contextmanager
def registry_key(path):
    with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, path, 0, winreg.KEY_SET_VALUE) as key:
        try:
            winreg.SetValueEx(key, "Canary", 0, winreg.REG_DWORD, 42)
            yield
        finally:
            winreg.DeleteKey(winreg.HKEY_CURRENT_USER, path)


@contextmanager
def fixtures():
    with ExitStack() as stack:
        label = "renkan.test." + uuid.uuid4().hex
        root = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=ROOT)))
        files = [root / p for p in ("library.db", "stage/page", "sibling/private", "backup")]
        picked = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=ROOT.parent))) / "picked.cbz"
        files.insert(2, picked)
        for directory, name in ((Path.home(), "secret"), (Path(tempfile.gettempdir()), "temp"),
                                (Path.home(), "hs_err_pid1.log")):
            private = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=directory)))
            files.append(private / name)
        for path in files:
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(b"*")
            assert path.read_bytes() == b"*"
        event = "Local\\" + label
        pipe = "\\\\.\\pipe\\" + label
        handle(stack, K.CreateEventW(None, True, False, event))
        pipe_handle = handle(stack, K.CreateNamedPipeW(pipe, 2, 8, 1, 512, 512, 0, None))
        inherited = handle(stack, K.CreateEventW(None, True, False, None))
        os.set_handle_inheritable(inherited, True)
        server = stack.enter_context(socket.socket())
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        server.settimeout(2)
        stack.enter_context(preferences(r"Software\JavaSoft"))
        stack.enter_context(preferences(label=label))
        registry = "Software\\Renkan-probe-" + label.removeprefix("renkan.test.")
        stack.enter_context(registry_key(registry))
        fmt = stack.enter_context(clipboard(label))
        lines = ["check", label, *files, inherited, pipe, event, fmt, server.getsockname()[1], "1.1.1.1"]
        startup = sp.STARTUPINFO(lpAttributeList={"handle_list": [inherited]})
        yield ("\n".join(map(str, lines)) + "\n").encode(), startup, server, inherited, root, pipe_handle, registry


def parse(data):
    return dict(line.split("=", 1) for line in data.decode().splitlines() if "=" in line)


def unconfined(image, cwd, data, startup=None):
    cmd = [image / "bin/java.exe", "-Xmx64m", "-XX:+UseSerialGC", "-Djava.awt.headless=true",
           "-Duser.home=.", "-Djava.io.tmpdir=.", "-cp", r"..\image\probe.jar", "Probe"]
    proc = sp.run(cmd, input=data, capture_output=True, startupinfo=startup, cwd=cwd, timeout=30)
    if proc.returncode or len(proc.stdout) < 4 or struct.unpack(">I", proc.stdout[:4])[0] != len(proc.stdout) - 4:
        raise RuntimeError((proc.returncode, proc.stderr[:800], proc.stdout[:200]))
    report = parse(proc.stdout[4:])
    return report


def control(fixture):
    data, startup, server, inherited, _, pipe, registry = fixture
    with tempfile.TemporaryDirectory(dir=ROOT) as tmp:
        shared = Path(tmp) / "shared"
        shared.mkdir()
        (shared / "canary").write_bytes(b"*")
        image = Path(tmp) / "image"
        shutil.copytree(ROOT / "image", image)
        cwd = Path(tmp) / "読"
        cwd.mkdir()
        with registry_key(registry + r"\Profile"):
            report = unconfined(image, cwd, data, startup)
        if report["loopback"] == "open":
            server.accept()[0].close()
        if K.WaitForSingleObject(inherited, 0) != 0:
            report["inherited"] = "unsignaled"
        if not K.ResetEvent(w.HANDLE(inherited)) or not K.DisconnectNamedPipe(w.HANDLE(pipe)):
            raise c.WinError(c.get_last_error())
        return report


def compare(before, ordinary, limited):
    for key, errors in DENIALS.items():
        initial, standard, lpac = (run.get(key, "missing") for run in (before, ordinary, limited))
        detail = f"{initial} -> {standard} -> {lpac}"
        if key == "clipboard" and os.environ.get("RENKAN_CLIPBOARD_FIXTURE") != "1":
            results.append((key, "UNVERIFIED", "disposable clipboard fixture disabled"))
        elif key == "clipboard" and CLIPBOARD_UNAVAILABLE:
            results.append((key, "UNVERIFIED", CLIPBOARD_UNAVAILABLE[0]))
        elif key in ("network", "dns") and initial not in ("open", "missing"):
            results.append((key, "UNVERIFIED", "control unavailable: " + detail))
        else:
            def denied(value):
                return value in errors or (key == "child" and any(code in value for code in errors))

            reachable = standard == "open" if key == "packages" else denied(standard)
            row(key, initial == "open" and reachable and denied(lpac), detail)
    for key, value in EXPECTED.items():
        control_ok = key not in {"environment", "registry profile", "HKLM version", "HKLM code page"} or before.get(key) == "open"
        row(key, control_ok and ordinary.get(key) == limited.get(key) == value,
            f"{before.get(key)} -> {ordinary.get(key)} -> {limited.get(key)}")


def compare_lowered(before, lowered):
    for key, errors in DENIALS.items():
        initial, value = before.get(key, "missing"), lowered.get(key, "missing")
        name, detail = "lowered " + key, f"{initial} -> {value}"
        if key == "clipboard" and os.environ.get("RENKAN_CLIPBOARD_FIXTURE") != "1":
            results.append((name, "UNVERIFIED", "disposable clipboard fixture disabled"))
        elif key == "clipboard" and CLIPBOARD_UNAVAILABLE:
            results.append((name, "UNVERIFIED", CLIPBOARD_UNAVAILABLE[0]))
        elif key in ("network", "dns") and initial not in ("open", "missing"):
            results.append((name, "UNVERIFIED", "control unavailable: " + detail))
        else:
            if key in ("loopback", "network"):
                errors = errors + LOWERED_SOCKET
            denied = value in errors or (key == "child" and any(code in value for code in errors))
            row(name, initial == "open" and denied, detail)
    for key, expected in LOWERED_EXPECTED.items():
        control_ok = key not in {"environment", "registry profile", "HKLM version", "HKLM code page"} or before.get(key) == "open"
        row("lowered " + key, control_ok and lowered.get(key) == expected, f"{before.get(key)} -> {lowered.get(key)}")


def lowered_reach(report, prefix):
    """Names the reasons a thread's evidence shows registry access after lowering, or none."""
    get = lambda name: report.get(f"lowered {prefix} {name}", "missing")  # noqa: E731
    problems = [name for name in LOWERED_KEYS if get(name) != "win5"]
    if get("thread") != "primary" or get("effective capabilities") != "0":
        problems.append("token")
    if get("key handles") != "0 readable=0":
        problems.append("key handles " + get("key handles"))
    if not re.fullmatch(r"\d+ capable=0", get("token handles")):
        problems.append("token handles " + get("token handles"))
    if not re.fullmatch(r"[1-9]\d* impersonating=0 errors=0", get("threads")):
        problems.append("threads " + get("threads"))
    return problems


def lowered_rows(mode, code, log):
    report = parse(log.encode())
    setup, resumed, _ = log.partition("resumed\n")
    readback = parse(setup.encode())
    rows = []

    def check(name, passed, detail):
        rows.append((name, "PASS" if passed else "FAIL", detail))

    check("lowered run" if mode == "lowered" else "lowered-native run",
          not code and "active=0 exit=0" in log and clean(), timing(log) if not code else log[-300:])
    primary = re.search(r"^token \S+ integrity=\S+ capabilities=(\d+) ", setup, re.MULTILINE)
    impersonation = readback.get("impersonation level")
    applied = (resumed and primary and primary[1] == "0" and impersonation == "2 capabilities=1"
               and readback.get("impersonation noAllAppPkg") == "1")
    check("lowered token readback", bool(applied),
          f"primary capabilities={primary[1] if primary else 'missing'}, impersonation level={impersonation}"
          + ("" if resumed else ", no resume marker"))
    held = re.fullmatch(r"\d+ readable=([1-9]\d*)", report.get("lowered held key handles", ""))
    closed_before = [name for name in LOWERED_KEYS if report.get(f"lowered before {name}") != "open"]
    before = (report.get("lowered before thread") == "impersonating level=2 capabilities=1"
              and not closed_before and report.get("lowered held open") == "open" and held)
    check("lowered before", bool(before),
          f"thread {report.get('lowered before thread')}, "
          + (f"{len(LOWERED_KEYS)} keys open" if not closed_before else "not open: " + ", ".join(closed_before))
          + f", held {report.get('lowered held open')}, scan {report.get('lowered held key handles')}")
    worker = lowered_reach(report, "worker")
    worker = [problem for problem in worker if not problem.startswith(("key handles", "threads"))]
    check("lowered startup thread", not worker, "primary token, all keys denied" if not worker else ", ".join(worker))
    if mode == "lowered":
        check("lowered JVM load", report.get("lowered jvm") == "loaded" and report.get("lowered winsock") == "0",
              f"jvm={report.get('lowered jvm')}, winsock={report.get('lowered winsock')}")
    counts = LOWERED_HANDLES.fullmatch(report.get("lowered registry handles", ""))
    if counts:
        found, cached, closed, skipped, failed, remaining = map(int, counts.groups())
        closed_all = (not failed and not remaining and found >= 1 and found == cached + closed + skipped
                      and report.get("lowered held after close") == "closed")
        check("lowered registry handles", closed_all,
              f"found {found} ({cached} cached roots), closed {closed}, skipped {skipped}, remaining {remaining}"
              + ("" if closed_all else f", failed {failed}, held {report.get('lowered held after close')}"))
    else:
        check("lowered registry handles", False, report.get("lowered registry handles", "missing"))
    check("lowered revert", report.get("lowered revert") == "ok", report.get("lowered revert", "missing"))
    for prefix in ("after", "java", "java thread") if mode == "lowered" else ("after",):
        problems = lowered_reach(report, prefix)
        check("lowered " + prefix, not problems,
              f"{len(LOWERED_KEYS)} keys denied, 0 registry handles, "
              f"{report[f'lowered {prefix} threads'].split()[0]} threads without impersonation"
              if not problems else "reachable: " + ", ".join(problems))
    rows.append(("lowered strict handles", "MEASURED", report.get("lowered strict handles", "missing")))
    rows.append(("lowered other threads", "MEASURED", report.get("lowered other threads", "missing")))
    return rows


def table():
    print("CHECK                         RESULT      CONTROL -> APPCONTAINER -> LPAC")
    for name, status, detail in results:
        print(f"{name:29} {status:11} {detail}")
    unverified = [name for name, status, _ in results if status == "UNVERIFIED"]
    print("Unverified:", ", ".join(unverified) or "none")
    return int(not results or any(r[1] == "FAIL" for r in results))


def profiles():
    result = set()
    try:
        mappings = winreg.OpenKey(winreg.HKEY_CURRENT_USER, MAPPINGS)
    except FileNotFoundError:
        return result
    with mappings:
        for i in range(winreg.QueryInfoKey(mappings)[0]):
            with winreg.OpenKey(mappings, winreg.EnumKey(mappings, i)) as item:
                try:
                    name = winreg.QueryValueEx(item, "Moniker")[0]
                except FileNotFoundError:
                    continue
                if name.startswith("renkan.test."):
                    result.add(name)
    return result


def launch(mode, *args, **kwargs):
    timeout = {"crash": 75, "registry-survey": 150}.get(mode, 45)
    proc = sp.run([EXE, mode, *args], capture_output=True, timeout=timeout, **kwargs)
    text = (proc.stdout + proc.stderr).decode(errors="replace")
    text = text.replace("\r\n", "\n")
    return proc.returncode, text


def clean():
    packages = Path(os.environ["LOCALAPPDATA"]) / "Packages"
    return not profiles() and not any(packages.glob("renkan.test.*")) and not any((ROOT / "sessions").iterdir())


def parent_death(mode, report=True):
    with ExitStack() as stack, sp.Popen([EXE, mode], stdout=sp.PIPE, stderr=sp.STDOUT, bufsize=0) as parent:
        try:
            deadline = time.monotonic() + 35
            buffer = b""
            while time.monotonic() < deadline:
                ready = w.DWORD()
                if not K.PeekNamedPipe(w.HANDLE(msvcrt.get_osfhandle(parent.stdout.fileno())), None, 0,
                                       None, c.byref(ready), None):
                    break
                if ready.value:
                    buffer += parent.stdout.read(min(ready.value, 4096))
                    if b"barrier " in buffer and buffer.endswith(b"\n"):
                        pid = int(buffer.split(b"barrier ")[1].split()[0])
                        child = handle(stack, K.OpenProcess(0x100000, False, pid))
                        assert K.WaitForSingleObject(child, 0) == 258
                        started = time.perf_counter()
                        parent.kill()
                        ended = K.WaitForSingleObject(child, 5000)
                        elapsed = (time.perf_counter() - started) * 1000
                        assert ended == 0
                        if report:
                            row(mode, ended == 0, f"only member exited in {elapsed:.1f} ms")
                        return buffer.decode(errors="replace").splitlines()
                elif parent.poll() is not None:
                    break
                else:
                    try:
                        parent.wait(timeout=0.01)
                    except sp.TimeoutExpired:
                        pass
            lines = buffer.decode(errors="replace").splitlines()
            if (mode == "ac-resumed" and "AC DACL error=set AC DACL 5" in lines
                    and "resumed" not in lines and parent.wait(timeout=5) == 0 and clean()):
                return lines
            raise RuntimeError(f"no barrier for {mode}: {lines[-3:]}")
        finally:
            if parent.poll() is None:
                parent.kill()
            parent.wait(timeout=5)


def profile_recovery(mode):
    lines = parent_death(mode, report=False)
    label = "protected AC recovery" if mode == "ac-resumed" else ".sid profile recovery"
    if mode == "ac-resumed" and "AC DACL error=set AC DACL 5" in lines:
        results.append((label, "UNVERIFIED", "set AC DACL 5"))
        return
    session, = (ROOT / "sessions").iterdir()
    package = Path(os.environ["LOCALAPPDATA"]) / "Packages" / session.name
    ready = profiles() == {session.name} and (package / "AC").is_dir()
    if mode == "ac-resumed":
        ready = ready and "AC DACL=protected" in lines and "resumed" in lines
    else:
        ready = ready and session.name.endswith(".sid") and "resumed" not in lines
    code, log = launch("recover")
    passed = (ready and not code and "recovered" in log and not session.exists()
              and not package.exists() and clean())
    row(label, passed, "session, profile and AC removed" if passed else f"ready={ready}, {log[-200:]}")


def readonly_file_test():
    with tempfile.TemporaryDirectory(dir=ROOT) as directory:
        canary = Path(directory) / "parent"
        canary.write_bytes(b"parent")
        parent_death("readonly-file")
        session, = (ROOT / "sessions").iterdir()
        marker = session / "読" / "previous"
        readonly = bool(marker.stat().st_file_attributes & stat.FILE_ATTRIBUTE_READONLY)
        code, log = launch("recover")
        passed = (readonly and not code and "recovered" in log and not marker.exists()
                  and clean() and canary.read_bytes() == b"parent")
        row("read-only file recovery", passed, "read-only marker removed, parent intact" if passed
            else f"read-only={readonly}, {log[-200:]}")


def junction_test():
    directory = ROOT / "junction-canary"
    directory.mkdir()
    marker = directory / "parent"
    try:
        marker.write_bytes(b"parent")
        parent_death("suspended", report=False)
        session, = (ROOT / "sessions").iterdir()
        scratch, = [p for p in session.iterdir() if p.name != "image"]
        report = unconfined(session / "image", scratch, b"junction\n")
        assert report["junction"] == "open" and (scratch / "junction/parent").read_bytes() == b"parent"
        exact = Path("\\\\?\\" + str(scratch)) / "marker. "
        exact.write_bytes(b"exact name")
        for suffix in DUMP_SUFFIXES:
            (scratch / ("marker" + suffix.upper())).write_bytes(b"synthetic")
        code, log = launch("recover")
        row("exact name cleanup", not code and not exact.exists(), log[-120:] if code else "")
        detected = log.splitlines().count("session dump found")
        row("session dump detection", not code and detected == len(DUMP_SUFFIXES),
            f"{detected} of {len(DUMP_SUFFIXES)} synthetic dump and archive markers")
        row("junction cleanup", not code and "recovered" in log and clean()
            and marker.read_bytes() == b"parent", log[-120:] if code else "parent intact")
    finally:
        marker.unlink(missing_ok=True)
        directory.rmdir()


def dump_roots():
    local = Path(os.environ["LOCALAPPDATA"])
    roots = {local / "CrashDumps", local / "Microsoft/Windows/WER",
             Path(os.environ["ProgramData"]) / "Microsoft/Windows/WER", ROOT}
    config = r"SOFTWARE\Microsoft\Windows\Windows Error Reporting\LocalDumps"
    status = []
    for scope, key in (("global", config), ("bootstrap.exe", config + r"\bootstrap.exe")):
        try:
            with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, key, 0, winreg.KEY_QUERY_VALUE) as settings:
                try:
                    folder, _ = winreg.QueryValueEx(settings, "DumpFolder")
                except FileNotFoundError:
                    status.append(scope + " present")
                else:
                    roots.add(Path(winreg.ExpandEnvironmentStrings(folder)))
                    status.append(scope + " present with DumpFolder")
        except FileNotFoundError:
            status.append(scope + " absent")
        except PermissionError:
            status.append(scope + " inaccessible")
    return roots, ", ".join(status)


def dump_snapshot(roots):
    pending = list(roots)
    dumps = set()
    inaccessible = set()
    while pending:
        folder = pending.pop()
        try:
            with os.scandir(folder) as entries:
                for entry in entries:
                    info = entry.stat(follow_symlinks=False)
                    if info.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT:
                        continue
                    if entry.is_dir(follow_symlinks=False):
                        pending.append(entry.path)
                    elif entry.name.lower().endswith(DUMP_SUFFIXES):
                        dumps.add((entry.path, info.st_size, info.st_mtime_ns))
        except FileNotFoundError:
            continue
        except PermissionError:
            inaccessible.add(str(folder))
    return dumps, inaccessible


def ac_subfolders(setup, response):
    counts = re.findall(r"^AC children=(\d{1,2})$", setup, re.MULTILINE)
    folders = re.findall(r"^AC child (\d+)=(.+) (inherited=[01] containerAllow=[01])$", setup, re.MULTILINE)
    writes = re.findall(r"^AC child write (\d+)=(.+)$", response, re.MULTILINE)
    if (counts != [str(len(folders))] or len(folders) > 64 or len(writes) != len(folders)
            or len(set(name for _, name, _ in folders)) != len(folders)):
        return None
    rows = []
    for i, ((index, name, flags), (written, outcome)) in enumerate(zip(folders, writes)):
        if index != str(i) or written != index:
            return None
        expected = flags == "inherited=1 containerAllow=0" and outcome == "denied"
        status = "MEASURED" if expected else "FAIL"
        rows.append(("AC/" + name, status, f"{flags} write={outcome}"))
    return rows


def readonly_test(mode="readonly"):
    code, log = launch(mode)
    print(mode, log.strip(), sep="\n")
    report = parse(log.encode())
    working, temp, ac = (report.get(key + " write") for key in ("working", "TEMP second name", "AC"))
    outcomes = ("denied", "wrote")
    folders = []
    if mode == "readonly-profileless":
        label = "profileless storage"
        if (code == 1 and report.get("profile") == "derived" and "resumed" not in log
                and log.splitlines()[-1] == "refused: create suspended 2" and clean()):
            results.append((label, "MEASURED", "launch refused: create suspended 2 (no registered profile)"))
            return
        folder = report.get("AC folder")
        observed = (report.get("profile") == "derived" and
                    ((folder == "absent" and ac in ("win3", "win2", "denied")) or
                     (folder == "present" and ac in outcomes)))
        detail = f"AC folder={folder}, AC write={ac}"
        if "AC lookup HRESULT" in report:
            detail += f", expected path (lookup HRESULT {report['AC lookup HRESULT']})"
    elif mode == "readonly-ac-denied":
        label = "protected AC storage"
        error = report.get("AC DACL error")
        setup, resumed, response = log.partition("resumed\n")
        if error == "set AC DACL 5" and not code and not resumed and clean():
            results.append((label, "UNVERIFIED", error))
            return
        folders = ac_subfolders(setup, response)
        observed = (not error and resumed and "AC DACL=protected" in setup.splitlines()
                    and ac in outcomes and folders is not None)
        detail = f"AC={ac}, subfolders={len(folders or [])}"
    else:
        label = "read-only storage"
        observed = ac in outcomes
        detail = f"AC={ac}"
    jvm = report.get("jvm", "")
    answered = (jvm == "answered" and report.get("runtime") == "open" and report.get("user.home") == "true"
                and report.get("java.io.tmpdir") == "true" and report.get("ErrorFileToStderr") == "true")
    failed = re.fullmatch(r"(load|create) failed -?[1-9]\d*", jvm)
    if (not code and "active=0 exit=0" in log and clean() and (answered or failed)
            and working in outcomes and temp in outcomes and observed):
        detail = f"JVM {jvm}, working={working}, TEMP (same directory)={temp}, {detail}"
        if working != "denied" or temp != "denied" or (mode != "readonly" and ac == "wrote"):
            row(label, False, "unexpected write: " + detail)
        else:
            results.append((label, "MEASURED", detail))
        results.extend(folders)
    else:
        row(label, False, log[-400:])


def survey_paths(listing):
    paths = {}
    stack = None
    lines = listing.split("\n")
    if lines and not lines[-1]:
        lines.pop()
    for line in lines:
        if line.startswith("#"):
            root = line[1:]
            if root not in SURVEY_ROOTS or root in paths:
                return None
            paths[root], stack = [], []
            continue
        depth, tab, name = line.partition("\t")
        if stack is None or not tab or not depth.isdigit() or not name \
                or not 1 <= int(depth) <= min(len(stack) + 1, SURVEY_DEPTH):
            return None
        stack[int(depth) - 1:] = [name]
        paths[root].append(root + "\\" + "\\".join(stack))
    return paths if set(paths) == set(SURVEY_ROOTS) else None


def hkcu_categories(paths):
    readable, vendors = set(), 0
    for path in paths:
        parts = path.split("\\")[1:]
        if len(parts) == 1:
            readable.add(parts[0] if parts[0] in HKCU_STANDARD else "other top-level")
        elif len(parts) == 2 and parts[0] == "Software":
            if parts[1] in HKCU_SOFTWARE_STANDARD:
                readable.add("Software\\" + parts[1])
            else:
                vendors += 1
    return sorted(readable), vendors


def survey_list(report, listing_bytes):
    fields = SURVEY_LIST.fullmatch(report.get("survey list", ""))
    if not fields:
        return None, "list summary missing or malformed"
    listed, truncated, errors = int(fields[1]), fields[2] == "1", int(fields[3])
    if errors:
        return None, f"{errors} list write errors"
    if listing_bytes is None:
        return None, "listing not copied"
    if listed != listing_bytes:
        return None, f"probe listed {listed} bytes but {listing_bytes} were copied"
    if listed > SURVEY_LIST_BYTES:
        return None, f"probe listed {listed} bytes, over the {SURVEY_LIST_BYTES} byte budget"
    if report.get("survey limits") != SURVEY_LIMITS:
        return None, "walk limits missing or unexpected"
    return truncated, f"bytes={listed} truncated={int(truncated)}, {SURVEY_LIMITS}"


def survey_target(outcome, size):
    if size == 1:
        return outcome if outcome in ("open", "denied", "absent") else None
    fields = SURVEY_GROUP.fullmatch(outcome)
    if not fields:
        return None
    present, readable, errors, total = map(int, fields.groups())
    if errors or total != size or not readable <= present <= total:
        return None
    return f"present={present} readable={readable} of {total}"


def survey_targets(report):
    targets = {key.removeprefix("target "): value for key, value in report.items() if key.startswith("target ")}
    if set(targets) != set(SURVEY_TARGETS):
        return "FAIL", f"{len(set(SURVEY_TARGETS) - set(targets))} targets missing, " \
                       f"{len(set(targets) - set(SURVEY_TARGETS))} unexpected"
    outcomes = {name: survey_target(targets[name], size) for name, size in SURVEY_TARGETS.items()}
    invalid = [name for name, outcome in outcomes.items() if outcome is None]
    if invalid:
        return "FAIL", "unexpected outcome for " + ", ".join(invalid)
    return "MEASURED", ", ".join(f"{name}={outcome}" for name, outcome in outcomes.items())


def survey_rows(report, paths, listing_bytes):
    rows = []
    truncated, list_detail = survey_list(report, listing_bytes)
    complete = truncated is False
    hkcu_walked = False
    for root in SURVEY_ROOTS:
        fields = SURVEY_FIELDS.fullmatch(report.get("survey " + root, ""))
        if not fields or paths is None:
            rows.append(("survey " + root, "FAIL", "counts missing or malformed" if not fields else "listing rejected"))
            continue
        attempted, opened, denied, absent, other, enum_errors, query_errors, unwalked = map(int, fields.groups()[:8])
        listed = len(paths[root])
        stop = fields[9]
        if root == "HKCU":
            hkcu_walked = stop == "none"
        consistent = (opened + denied + absent + other == attempted and not enum_errors and not query_errors
                      and attempted <= SURVEY_KEYS and (stop != "keys" or attempted == SURVEY_KEYS)
                      and listed <= max(0, opened - 1) and (not complete or listed == max(0, opened - 1)))
        detail = (f"opened {opened} of {attempted} keys, denied {denied}, absent {absent}, other {other}, "
                  f"enumeration errors {enum_errors}, query errors {query_errors}, "
                  f"{unwalked} keys below depth limit, truncated={fields[9]}, {fields[10]} ms")
        rows.append(("survey " + root, "MEASURED" if consistent else "FAIL", detail))
    rows.append(("survey targets", *survey_targets(report)))
    if paths is not None:
        categories, vendors = hkcu_categories(paths["HKCU"])
        detail = ", ".join(categories) + f"; {vendors} other HKCU\\Software keys"
        rows.append(("survey HKCU categories", "MEASURED", detail if complete and hkcu_walked else "at least " + detail))
    rows.append(("survey list", "FAIL" if truncated is None else "MEASURED", list_detail))
    return rows


def survey_failures(code, head, marker, copied, listing_bytes):
    reasons = [f"launcher exit {code}"] if code else []
    if "active=0 exit=0" not in head:
        reasons.append("probe did not exit cleanly")
    if not marker:
        reasons.append("listing delimiter missing")
    if not copied:
        reasons.append("copied byte count missing")
    elif int(copied[1]) != listing_bytes:
        reasons.append(f"copied {int(copied[1])} bytes")
        if marker:
            reasons.append(f"listing holds {listing_bytes} bytes")
    if not clean():
        reasons.append("session not cleaned")
    return reasons


def registry_survey():
    code, log = launch("registry-survey")
    head, marker, listing = log.partition("survey listing:\n")
    report = parse(head.encode())
    copied = re.search(r"^survey copy bytes=(\d+)$", head, re.MULTILINE)
    listing_bytes = len(listing.encode()) if marker else None
    paths = survey_paths(listing) if marker else None
    failures = survey_failures(code, head, marker, copied, listing_bytes)
    if failures:
        paths = listing_bytes = None
        row("registry survey", False, "; ".join(failures))
    if paths is not None:
        output = ROOT / "registry-survey" / f"{time.strftime('%Y%m%d-%H%M%S')}-{os.getpid()}.txt"
        output.parent.mkdir(exist_ok=True)
        output.write_text("".join(path + "\n" for root in SURVEY_ROOTS for path in paths[root]), encoding="utf-8")
        print("registry survey key list:", output)
    results.extend(survey_rows(report, paths, listing_bytes))


def exchange_evidence(log):
    response = re.search(r"^response bytes=(\d+)$", log, re.MULTILINE)
    file = re.search(r"^marker bytes=(\d+)$", log, re.MULTILINE)
    job = re.search(r"^WriteTransferCount=(\d+)$", log, re.MULTILINE)
    if response and file and job and int(response[1]) > 0 and int(file[1]) == 36:
        results.append(("normal writes", "MEASURED",
                        f"WriteTransferCount={job[1]}, response {response[1]} + 4 header, file {file[1]} bytes"))
    else:
        row("normal writes", False, log[-400:])


def scratch_test(mode="scratch"):
    code, log = launch(mode)
    name = mode + " cutoff"
    poll = re.search(r"^write limit exceeded at (\d+) bytes$", log, re.MULTILINE)
    file = re.search(r"^scratch file bytes=(\d+)$", log, re.MULTILINE)
    limit = 1024 * 1024
    if poll and file:
        writes, size = int(poll[1]), int(file[1])
        detail = (f"first over-limit job poll {writes} bytes ({writes - limit} over), "
                  f"final file {size} bytes ({max(0, size - limit)} over), {timing(log)}")
        passed = code != 0 and writes > limit and "active=0 exit=77" in log and clean()
        if mode == "after-reply":
            passed = passed and "reply acknowledged" in log[:poll.start()]
        row(name, passed, detail)
    else:
        row(name, False, log[-400:])


def crash_and_lifecycle():
    roots, settings = dump_roots()
    before, hidden = dump_snapshot(roots)
    code, log = launch("crash")
    crashed = (not code and "crash=armed" in log and "active=0 exit=1" in log and clean()
               and "HotSpot fatal exception 0xE0524B4E in checks.dll" in log)
    row("native crash", crashed, (timing(log) if crashed else repr(log[-250:])) + ", LocalDumps " + settings)
    session_dumps = log.splitlines().count("session dump found")
    after, blocked = dump_snapshot(roots)
    lifecycle()
    final, inaccessible = dump_snapshot(roots)
    changed = (after | final) - before
    unavailable = (blocked | inaccessible) - hidden
    row("no new readable dump", crashed and not session_dumps and not changed and not unavailable,
        f"{session_dumps} session dumps or archives, {len(changed)} new or changed, "
        f"{len(unavailable)} newly inaccessible, {len(hidden)} inaccessible initially")


def lifecycle():
    junction_test()
    code, log = launch("jvm-diagnostic")
    dropped = re.search(r"^JVM diagnostics dropped=([1-9]\d*)$", log, re.MULTILINE)
    framed = (not code and dropped and "jvm=create failed -6" in log.splitlines()
              and "RenkanInvalidOption" not in log and "active=0 exit=0" in log and clean())
    row("framed JVM refusal", framed, f"JNI_EINVAL, {dropped[0]}" if framed else log[-400:])
    code, log = launch("unframed")
    refused = (code == 1 and f"refused length {int.from_bytes(b'oops', 'big')}" in log.splitlines()
               and "refused: oversized frame" in log and clean())
    row("unframed stderr", refused, "refused before allocation" if refused else log[-400:])
    code, log = launch("printing")
    safe = not code and "print=A????B\n" in log and "\033" not in log
    row("safe frame output", safe, "" if safe else repr(log[-300:]))
    for stage in ("profile", "acl", "job", "attributes", "assignment"):
        code, log = launch("fail-" + stage)
        row("refuse " + stage, code != 0 and "injected " + stage in log and "resumed" not in log and clean())
    code, log = launch("blocked")
    row("blocked executable", code != 0 and "create suspended 32" in log and "resumed" not in log and clean(),
        log.splitlines()[-1])
    for mode in ("normal", "kill", "oversize", "timeout"):
        code, log = launch(mode)
        expected = "refused length 2147483647" if mode == "oversize" else "fresh=true"
        status = "exit=0" if mode == "normal" else "exit=77"
        row(mode, not code and "active=0" in log and expected in log and status in log and clean()
            and (mode != "timeout" or "cancelled read" in log), timing(log))
        if mode == "normal":
            exchange_evidence(log)
        if mode in ("normal", "kill"):
            again, second = launch("normal")
            row("fresh after " + mode, not again and "fresh=true" in second and clean()
                and token(log) != token(second))
    for mode in ("suspended", "stall"):
        parent_death(mode)
        leftovers = list((ROOT / "sessions").glob("renkan.test.*"))
        assert len(leftovers) == 1 and profiles() == {leftovers[0].name}
        marker = leftovers[0] / "読" / "previous"
        if mode == "stall":
            assert marker.is_file()
        else:
            marker.write_bytes(b"*")
        old = leftovers[0].name
        profile = Path(os.environ["LOCALAPPDATA"]) / "Packages" / old
        assert profile.is_dir()
        (profile / "previous").write_bytes(b"*")
        with marker.open("rb"):
            code, log = launch("normal")
            row("held file " + mode, code != 0 and "resumed" not in log and marker.exists())
        code, log = launch("normal", old)
        row("reject reuse " + mode, code != 0 and "resumed" not in log and "unexpected arguments" in log
            and "recovered" in log and clean())
        code, log = launch("normal")
        row("recover " + mode, not code and "fresh=true" in log
            and not leftovers[0].exists() and not profile.exists() and clean())
    readonly_file_test()
    profile_recovery("ac-resumed")
    profile_recovery("sid-suspended")


def timing(log):
    return next((line for line in log.splitlines() if line.startswith("reap ")), log[-100:])


def token(log):
    return next(line.split()[1] for line in log.splitlines() if line.startswith("token "))


def job_evidence(mode, log):
    label = {"lpac": "LPAC", "lowered": "Lowered", "lowered-native": "Lowered native"}.get(mode, "AppContainer")
    setup = log.partition("resumed")[0]
    ui = re.search(r"^job .* UI=(\d+)$", setup, re.MULTILINE)
    row(label + " UI limits", bool(ui and ui[1] == "255"), "UI=" + (ui[1] if ui else "missing"))
    attr = re.search(r"^noAllAppPkg=([01]|unavailable)$", setup, re.MULTILINE)
    if attr and attr[1] == "unavailable" and re.search(r"^token attribute error=(50|87)$", setup, re.MULTILINE):
        results.append((label + " token", "UNVERIFIED", attr[0]))
    else:
        expected = "0" if mode == "check" else "1"
        row(label + " token", bool(attr and attr[1] == expected), attr[0] if attr else "missing")


def confined(mode, fixture, logs=None):
    data, startup, server, inherited, root, pipe, registry = fixture
    request = root / "request"
    request.write_bytes(data)
    try:
        code, log = launch(mode, request, startupinfo=startup)
    finally:
        for key in (r"\Readable\Child", r"\Readable", r"\Profile"):
            try:
                winreg.DeleteKey(winreg.HKEY_CURRENT_USER, registry + key)
            except FileNotFoundError:
                pass
    if logs is not None:
        logs.append((code, log))
    print(mode, log.strip() if code else log.partition("resumed")[0].strip(), timing(log), sep="\n")
    job_evidence(mode, log)
    report = parse(log.encode()) if not code else {}
    if K.WaitForSingleObject(inherited, 0) != 258:
        report["inherited"] = "open"
    if select.select([server], [], [], 0)[0]:
        server.accept()[0].close()
        report["loopback"] = "listener accepted"
    if report.get("pipe") == "open" and not K.DisconnectNamedPipe(w.HANDLE(pipe)):
        raise c.WinError(c.get_last_error())
    if not K.ResetEvent(w.HANDLE(inherited)):
        raise c.WinError(c.get_last_error())
    return report


def run_suite():
    os.environ["RENKAN_PARENT"] = "canary"
    code, log = launch("recover")
    if code or not clean():
        raise RuntimeError("startup cleanup failed " + log)
    readonly_test()
    readonly_test("readonly-profileless")
    readonly_test("readonly-ac-denied")
    with fixtures() as fixture:
        before = control(fixture)
        ordinary = confined("check", fixture)
        limited = confined("lpac", fixture)
        compare(before, ordinary, limited)
        for mode in ("lowered-native", "lowered"):
            logs = []
            lowered = confined(mode, fixture, logs)
            if mode == "lowered":
                compare_lowered(before, lowered)
            results.extend(lowered_rows(mode, *logs[0]))
    registry_survey()
    scratch_test()
    scratch_test("after-reply")
    crash_and_lifecycle()


def main():
    if sys.platform != "win32":
        sys.exit("The Windows host suite requires Windows")
    if not __debug__:
        sys.exit("Run with assertions enabled")
    try:
        run_suite()
    except BaseException as error:
        row("Suite", False, repr(error))
        raise
    finally:
        code, log = launch("recover")
        row("cleanup", not code and clean(), f"{len(profiles())} mappings")
        status = table()
    return status


if __name__ == "__main__":
    raise SystemExit(main())

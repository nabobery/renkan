#include "job.h"
#include <fstream>

struct Channel {
    Handle parent, child;
    HANDLE job;

    bool withinBudget() const {
        JOBOBJECT_BASIC_AND_IO_ACCOUNTING_INFORMATION info{};
        if (!QueryInformationJobObject(job, JobObjectBasicAndIoAccountingInformation, &info, sizeof(info), nullptr))
            return false;
        if (info.IoInfo.WriteTransferCount <= 1024 * 1024) return true;
        std::cout << "write limit exceeded at " << info.IoInfo.WriteTransferCount << " bytes\n";
        return false;
    }

    bool wait(HANDLE event, ULONGLONG deadline) const {
        for (;;) {
            auto now = GetTickCount64();
            if (now >= deadline || !withinBudget()) return false;
            auto result = WaitForSingleObject(event, DWORD(std::min<ULONGLONG>(25, deadline - now)));
            if (result != WAIT_TIMEOUT) return result == WAIT_OBJECT_0;
        }
    }

    Channel(HANDLE owner, bool send) : job(owner) {
        auto name = L"\\\\.\\pipe\\" + uniqueName();
        parent = own(CreateNamedPipeW(name.c_str(), FILE_FLAG_FIRST_PIPE_INSTANCE | FILE_FLAG_OVERLAPPED |
                          (send ? PIPE_ACCESS_OUTBOUND : PIPE_ACCESS_INBOUND), PIPE_REJECT_REMOTE_CLIENTS,
                          1, 8192, 8192, 0, nullptr), "private pipe");
        SECURITY_ATTRIBUTES security{sizeof(security), nullptr, TRUE};
        child = own(CreateFileW(name.c_str(), send ? GENERIC_READ : GENERIC_WRITE, 0, &security,
                                OPEN_EXISTING, SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION, nullptr), "pipe client");
        ULONG pid;
        check(GetNamedPipeClientProcessId(parent.get(), &pid), "pipe peer");
        require(pid == GetCurrentProcessId(), "unexpected pipe peer");
    }

    bool transfer(bool send, void* data, DWORD size, ULONGLONG deadline) {
        auto event = own(CreateEventW(nullptr, TRUE, FALSE, nullptr), "I/O event");
        BYTE* bytes = static_cast<BYTE*>(data);
        while (size) {
            if (GetTickCount64() >= deadline) return false;
            if (send) require(withinBudget(), "write limit or accounting unavailable");
            OVERLAPPED op{};
            op.hEvent = event.get();
            DWORD done;
            BOOL ok = send ? WriteFile(parent.get(), bytes, size, &done, &op)
                           : ReadFile(parent.get(), bytes, size, &done, &op);
            if (!ok) {
                check(GetLastError() == ERROR_IO_PENDING, "pipe transfer");
                if (!wait(event.get(), deadline)) {
                    CancelIoEx(parent.get(), &op);
                    if (WaitForSingleObject(event.get(), 1000) != WAIT_OBJECT_0) ExitProcess(3);
                    require(withinBudget(), "write limit or accounting unavailable");
                    return false;
                }
                check(GetOverlappedResult(parent.get(), &op, &done, FALSE), "pipe completion");
            }
            if (!send) require(withinBudget(), "write limit or accounting unavailable");
            require(done && done <= size, "short transfer");
            size -= done;
            bytes += done;
        }
        return true;
    }
};

struct Attributes {
    std::vector<BYTE> memory;
    LPPROC_THREAD_ATTRIBUTE_LIST list;

    explicit Attributes(DWORD count) {
        SIZE_T bytes = 0;
        InitializeProcThreadAttributeList(nullptr, count, 0, &bytes);
        require(bytes && bytes < 65536, "attribute length");
        memory.resize(bytes);
        list = reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(memory.data());
        check(InitializeProcThreadAttributeList(list, count, 0, &bytes), "attributes");
    }
    ~Attributes() { DeleteProcThreadAttributeList(list); }

    template<class T>
    void add(DWORD_PTR key, T& value) {
        check(UpdateProcThreadAttribute(list, 0, key, &value, sizeof(value), nullptr, nullptr), "set attribute");
    }
};

void barrier(DWORD pid) {
    std::cout << "barrier " << pid << std::endl;
    auto event = own(CreateEventW(nullptr, FALSE, FALSE, nullptr), "test barrier");
    WaitForSingleObject(event.get(), 15000);
    throw std::runtime_error("parent survived barrier");
}

Handle openScratch(HANDLE session) {
    auto scratch = openChild(session, L"\u8aad", FILE_LIST_DIRECTORY);
    require(!(attributes(scratch.get()) & FILE_ATTRIBUTE_REPARSE_POINT), "redirected scratch");
    return scratch;
}

void reportScratchSize(const fs::path& directory) try {
    auto session = openDirectory(directory);
    auto scratch = openScratch(session.get());
    auto file = openChild(scratch.get(), L"large", FILE_READ_DATA);
    require(!(attributes(file.get()) & FILE_ATTRIBUTE_REPARSE_POINT), "redirected scratch file");
    LARGE_INTEGER size;
    check(GetFileSizeEx(file.get(), &size), "scratch file size");
    std::cout << "scratch file bytes=" << size.QuadPart << "\n";
} catch (const std::exception& error) {
    std::cerr << "scratch size unavailable: " << error.what() << "\n";
}

void verifyCrash(const fs::path& directory, DWORD pid) {
    auto session = openDirectory(directory);
    auto scratch = openScratch(session.get());
    auto file = openChild(scratch.get(), L"hs_err_pid" + std::to_wstring(pid) + L".log", FILE_READ_DATA);
    require(!(attributes(file.get()) & FILE_ATTRIBUTE_REPARSE_POINT), "redirected crash log");
    char bytes[4096];
    DWORD read;
    check(ReadFile(file.get(), bytes, sizeof(bytes), &read, nullptr), "read crash log");
    string log(bytes, read);
    require(log.find("fatal error") != string::npos && log.find("checks.dll") != string::npos &&
            (log.find("e0524b4e") != string::npos || log.find("E0524B4E") != string::npos),
            "missing native crash evidence");
    std::cout << "HotSpot fatal exception 0xE0524B4E in checks.dll\n";
}

void copySurvey(const fs::path& directory) {
    auto session = openDirectory(directory);
    auto scratch = openScratch(session.get());
    auto file = openChild(scratch.get(), L"survey", FILE_READ_DATA);
    require(!(attributes(file.get()) & FILE_ATTRIBUTE_REPARSE_POINT), "redirected survey list");
    LARGE_INTEGER size;
    check(GetFileSizeEx(file.get(), &size), "survey list size");
    require(size.QuadPart >= 0 && size.QuadPart <= 1024 * 1024, "survey list length");
    string list(size_t(size.QuadPart), '\0');
    DWORD read = 0;
    if (!list.empty()) check(ReadFile(file.get(), list.data(), DWORD(list.size()), &read, nullptr), "read survey list");
    require(read == list.size(), "short survey list");
    std::cout << "survey copy bytes=" << read << "\nsurvey listing:\n";
    std::cout.write(list.data(), list.size());
    std::cout.flush();
}

bool loweredMode(const string& mode) {
    return mode == "lowered" || mode == "lowered-native";
}

bool traceMode(const string& mode) {
    return mode == "loader-trace" || mode == "loader-trace-registry";
}

DWORD receive(Channel& data, const string& mode, ULONGLONG deadline, string* text = nullptr) {
    DWORD header;
    require(data.transfer(false, &header, sizeof(header), deadline), "header timeout");
    DWORD length = _byteswap_ulong(header);
    if (length > 8192) {
        std::cout << "refused length " << length << "\n";
        require(mode == "oversize" && length == INT_MAX, "oversized frame");
        return 0;
    }
    require(length && mode != "oversize", "unexpected header");
    string result(length, '\0');
    require(data.transfer(false, result.data(), length, deadline), "body timeout");
    for (char& byte : result) {
        if (byte != '\n' && (byte < ' ' || byte > '~')) byte = '?';
    }
    std::cout << result;
    if (text) *text = result;
    return length;
}

void exchange(Channel& control, Channel& data, const string& mode, string& request,
              DWORD pid, HANDLE process, const fs::path& directory) {
    auto deadline = GetTickCount64() + (mode == "registry-survey" ? 90000 : 30000);
    require(control.transfer(true, request.data(), DWORD(request.size()), deadline), "control timeout");
    if (readOnlyStorage(mode) || mode == "lowered") receive(data, mode, deadline);
    string text;
    DWORD length = receive(data, mode, deadline, &text);
    while (traceMode(mode) && length && text.find("trace end\n") == string::npos) {
        length = receive(data, mode, deadline, &text);
    }
    if (!length) return;
    if (mode == "stall" || mode == "readonly-file") barrier(pid);
    if (mode == "timeout") {
        DWORD header;
        require(!data.transfer(false, &header, sizeof(header), GetTickCount64() + 200), "unexpected data");
        std::cout << "cancelled read\n";
    } else if (mode != "kill" && mode != "scratch") {
        if (mode == "after-reply") {
            char ack = '!';
            require(control.transfer(true, &ack, 1, deadline), "reply acknowledgement timeout");
            std::cout << "reply acknowledged\n";
        }
        DWORD exitWait = mode == "crash" ? 30000 : 5000;
        require(data.wait(process, GetTickCount64() + exitWait), "exit timeout or write limit");
        require(data.withinBudget(), "write limit or accounting unavailable");
        DWORD status;
        check(GetExitCodeProcess(process, &status), "read exit");
        require(status == (mode == "crash" ? 1u : 0u), "unexpected probe exit", status);
        if (mode == "normal") {
            auto info = query<JOBOBJECT_BASIC_AND_IO_ACCOUNTING_INFORMATION>(
                data.job, JobObjectBasicAndIoAccountingInformation);
            std::cout << "response bytes=" << length << "\nWriteTransferCount=" << info.IoInfo.WriteTransferCount << "\n";
        }
        if (mode == "crash") verifyCrash(directory, pid);
    }
}

std::unique_ptr<void, decltype(&LocalFree)> registryReadSid() {
    PSID *groups, *caps;
    DWORD groupCount, capCount;
    check(DeriveCapabilitySidsFromName(L"registryRead", &groups, &groupCount, &caps, &capCount),
          "derive registryRead");
    for (DWORD i = 0; i < groupCount; ++i) LocalFree(groups[i]);
    LocalFree(groups);
    std::unique_ptr<void, decltype(&LocalFree)> sid(nullptr, LocalFree);
    if (capCount == 1) sid.reset(caps[0]);
    else for (DWORD i = 0; i < capCount; ++i) LocalFree(caps[i]);
    LocalFree(caps);
    require(sid != nullptr, "registryRead SID");
    return sid;
}

// Creates a volatile canary key under the fixture key with the given access list and a DWORD value of 42.
HKEY createCanary(HKEY parent, const wchar_t* name, const wstring& acl) {
    PSECURITY_DESCRIPTOR raw;
    check(ConvertStringSecurityDescriptorToSecurityDescriptorW(acl.c_str(), SDDL_REVISION_1, &raw, nullptr),
          "registry fixture ACL");
    std::unique_ptr<void, decltype(&LocalFree)> descriptor(raw, LocalFree);
    SECURITY_ATTRIBUTES security{sizeof(security), raw, FALSE};
    DWORD disposition;
    HKEY key;
    auto status = RegCreateKeyExW(parent, name, 0, nullptr, REG_OPTION_VOLATILE, KEY_SET_VALUE | KEY_CREATE_SUB_KEY,
                                  acl.empty() ? nullptr : &security, &key, &disposition);
    require(!status, "create registry fixture", status);
    if (disposition != REG_CREATED_NEW_KEY) {
        RegCloseKey(key);
        require(false, "registry fixture exists");
    }
    const DWORD canary = 42;
    status = RegSetValueExW(key, L"Canary", 0, REG_DWORD, reinterpret_cast<const BYTE*>(&canary), sizeof(canary));
    if (status) RegCloseKey(key);
    require(!status, "write registry fixture", status);
    return key;
}

// Adds canaries that only a token holding registryRead can read: one key granted to the capability and a child
// that inherits the grant. They stand in for the system and user keys the capability opens.
void grantReadableCanaries(HKEY root, const wstring& owner) {
    auto capability = registryReadSid();
    auto acl = L"D:P(A;CI;KA;;;" + owner + L")(A;CI;KR;;;" + sidText(capability.get()) + L")";
    std::unique_ptr<HKEY__, decltype(&RegCloseKey)> readable(createCanary(root, L"Readable", acl), RegCloseKey);
    RegCloseKey(createCanary(readable.get(), L"Child", L""));
    std::cout << "readable canaries=2\n";
}

wstring fixtureId(const string& request) {
    const string prefix = "check\nrenkan.test.";
    require(request.compare(0, prefix.size(), prefix) == 0, "fixture label");
    auto id = request.substr(prefix.size(), 32);
    require(id.size() == 32 && id.find_first_not_of("0123456789abcdef") == string::npos &&
            request.at(prefix.size() + id.size()) == '\n', "fixture ID");
    return wstring(id.begin(), id.end());
}

void grantRegistryCanary(const string& request, PSID sid, bool readable) {
    auto path = L"Software\\Renkan-probe-" + fixtureId(request);
    HKEY root;
    auto status = RegOpenKeyExW(HKEY_CURRENT_USER, path.c_str(), 0, KEY_CREATE_SUB_KEY, &root);
    require(!status, "open registry fixture", status);
    std::unique_ptr<HKEY__, decltype(&RegCloseKey)> parent(root, RegCloseKey);
    auto user = tokenInfo(GetCurrentProcessToken(), TokenUser);
    auto owner = sidText(reinterpret_cast<TOKEN_USER*>(user.data())->User.Sid);
    auto acl = L"D:P(A;;KA;;;" + owner + L")(A;;0x1;;;" + sidText(sid) + L")";
    PSECURITY_DESCRIPTOR raw;
    check(ConvertStringSecurityDescriptorToSecurityDescriptorW(acl.c_str(), SDDL_REVISION_1, &raw, nullptr),
          "registry fixture ACL");
    std::unique_ptr<void, decltype(&LocalFree)> descriptor(raw, LocalFree);
    SECURITY_ATTRIBUTES security{sizeof(security), raw, FALSE};
    DWORD disposition;
    HKEY key;
    status = RegCreateKeyExW(root, L"Profile", 0, nullptr, REG_OPTION_VOLATILE, KEY_SET_VALUE,
                             &security, &key, &disposition);
    require(!status, "create registry fixture", status);
    std::unique_ptr<HKEY__, decltype(&RegCloseKey)> granted(key, RegCloseKey);
    require(disposition == REG_CREATED_NEW_KEY, "registry fixture exists");
    const DWORD canary = 42;
    status = RegSetValueExW(key, L"Canary", 0, REG_DWORD, reinterpret_cast<const BYTE*>(&canary), sizeof(canary));
    require(!status, "write registry fixture", status);
    if (readable) grantReadableCanaries(root, owner);
}

fs::path storageFixture(PSID sid, const wstring& name, bool profileless) {
    PWSTR folder;
    auto result = GetAppContainerFolderPath(sidText(sid).c_str(), &folder);
    if (profileless && FAILED(result)) {
        std::cout << "AC lookup HRESULT=" << result << "\n";
        return packageDirectory(name) / "AC";
    }
    require(SUCCEEDED(result), "resolve profile storage", result);
    std::unique_ptr<void, decltype(&CoTaskMemFree)> owned(folder, CoTaskMemFree);
    if (!profileless) require(fs::is_directory(folder), "missing profile storage");
    return folder;
}

// Returns an impersonation token for the session's container that holds registryRead. Windows builds it for a
// second suspended process created exactly like the helper, which never runs and is terminated at once.
Handle impersonationToken(const fs::path& exe, const fs::path& cwd, wstring env, PSID sid, PSID capability) {
    auto job = own(CreateJobObjectW(nullptr, nullptr), "token job");
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{};
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE | JOB_OBJECT_LIMIT_ACTIVE_PROCESS;
    limits.BasicLimitInformation.ActiveProcessLimit = 1;
    check(SetInformationJobObject(job.get(), JobObjectExtendedLimitInformation, &limits, sizeof(limits)),
          "token job limits");
    SID_AND_ATTRIBUTES cap{capability, SE_GROUP_ENABLED};
    SECURITY_CAPABILITIES security{sid, &cap, 1, 0};
    HANDLE owner = job.get();
    DWORD policy = PROCESS_CREATION_CHILD_PROCESS_RESTRICTED;
    DWORD optOut = PROCESS_CREATION_ALL_APPLICATION_PACKAGES_OPT_OUT;
    Attributes attrs(4);
    attrs.add(PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES, security);
    attrs.add(PROC_THREAD_ATTRIBUTE_CHILD_PROCESS_POLICY, policy);
    attrs.add(PROC_THREAD_ATTRIBUTE_JOB_LIST, owner);
    attrs.add(PROC_THREAD_ATTRIBUTE_ALL_APPLICATION_PACKAGES_POLICY, optOut);
    STARTUPINFOEXW info{};
    info.StartupInfo.cb = sizeof(info);
    info.lpAttributeList = attrs.list;
    wchar_t command[] = L"bootstrap.exe";
    PROCESS_INFORMATION pi{};
    check(CreateProcessW(exe.c_str(), command, nullptr, nullptr, FALSE, DETACHED_PROCESS | CREATE_SUSPENDED |
              CREATE_UNICODE_ENVIRONMENT | EXTENDED_STARTUPINFO_PRESENT, env.data(), cwd.c_str(),
              &info.StartupInfo, &pi), "create token source");
    Handle process(pi.hProcess), thread(pi.hThread);
    HANDLE raw = nullptr;
    BOOL opened = OpenProcessToken(pi.hProcess, TOKEN_DUPLICATE | TOKEN_QUERY, &raw);
    DWORD error = GetLastError();
    Handle source(opened ? raw : nullptr);
    check(TerminateProcess(pi.hProcess, 78), "terminate token source");
    require(WaitForSingleObject(pi.hProcess, 5000) == WAIT_OBJECT_0, "wait for token source");
    if (!opened) require(false, "open token source", error);
    HANDLE copy;
    check(DuplicateTokenEx(source.get(), TOKEN_IMPERSONATE | TOKEN_QUERY, nullptr, SecurityImpersonation,
                           TokenImpersonation, &copy), "duplicate impersonation token");
    return Handle(copy);
}

// Sets the impersonation token on the helper's suspended initial thread and reads back what Windows applied.
// Windows can silently lower an impersonation it does not allow to identification level, so the level is checked.
void impersonate(HANDLE thread, HANDLE token, PSID sid, PSID capability) {
    HANDLE target = thread;
    check(SetThreadToken(&target, token), "set thread token");
    HANDLE raw;
    check(OpenThreadToken(thread, TOKEN_QUERY, TRUE, &raw), "open thread token");
    Handle applied(raw);
    auto level = tokenInfo(raw, TokenImpersonationLevel);
    auto app = tokenInfo(raw, TokenIsAppContainer);
    auto container = tokenInfo(raw, TokenAppContainerSid);
    auto capabilities = tokenInfo(raw, TokenCapabilities);
    auto il = tokenInfo(raw, TokenIntegrityLevel);
    auto value = *reinterpret_cast<SECURITY_IMPERSONATION_LEVEL*>(level.data());
    auto applySid = reinterpret_cast<TOKEN_APPCONTAINER_INFORMATION*>(container.data())->TokenAppContainer;
    auto caps = reinterpret_cast<TOKEN_GROUPS*>(capabilities.data());
    auto integrity = reinterpret_cast<TOKEN_MANDATORY_LABEL*>(il.data())->Label.Sid;
    std::cout << "impersonation level=" << value << " capabilities=" << caps->GroupCount << "\n";
    require(value == SecurityImpersonation, "impersonation level", value);
    require(*reinterpret_cast<DWORD*>(app.data()) && applySid && EqualSid(applySid, sid) &&
            IsWellKnownSid(integrity, WinLowLabelSid), "impersonation token");
    require(caps->GroupCount == 1 && EqualSid(caps->Groups[0].Sid, capability) &&
            (caps->Groups[0].Attributes & SE_GROUP_ENABLED), "impersonation capability");
    verifyPackageOptOut(raw, true, "impersonation ", true);
}

void launch(const fs::path& directory, PSID sid, const string& mode, string request) {
    auto job = makeJob(mode);
    Channel control(job.get(), true), data(job.get(), false);
    SECURITY_CAPABILITIES security{sid, nullptr, 0, 0};
    SID_AND_ATTRIBUTES cap{};
    const bool lpac = mode != "check";
    std::unique_ptr<void, decltype(&LocalFree)> registrySid(nullptr, LocalFree);
    if (lpac && mode != "lpac-empty" && mode != "loader-trace") registrySid = registryReadSid();
    if (registrySid && !loweredMode(mode)) {
        cap = {registrySid.get(), SE_GROUP_ENABLED};
        security.Capabilities = &cap;
        security.CapabilityCount = 1;
    }
    HANDLE pipes[] = {control.child.get(), data.child.get()};
    HANDLE owner = job.get();
    DWORD policy = PROCESS_CREATION_CHILD_PROCESS_RESTRICTED;
    DWORD optOut = PROCESS_CREATION_ALL_APPLICATION_PACKAGES_OPT_OUT;
    inject(mode, "attributes");
    Attributes attrs(5);
    attrs.add(PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES, security);
    attrs.add(PROC_THREAD_ATTRIBUTE_HANDLE_LIST, pipes);
    attrs.add(PROC_THREAD_ATTRIBUTE_CHILD_PROCESS_POLICY, policy);
    attrs.add(PROC_THREAD_ATTRIBUTE_JOB_LIST, owner);
    if (lpac) attrs.add(PROC_THREAD_ATTRIBUTE_ALL_APPLICATION_PACKAGES_POLICY, optOut);
    STARTUPINFOEXW info{};
    info.StartupInfo.cb = sizeof(info);
    info.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    info.StartupInfo.hStdInput = pipes[0];
    info.StartupInfo.hStdOutput = info.StartupInfo.hStdError = pipes[1];
    info.lpAttributeList = attrs.list;
    auto cwd = directory / L"読";
    auto exe = directory / L"image\\bin\\bootstrap.exe";
    wchar_t system[MAX_PATH];
    auto length = GetWindowsDirectoryW(system, MAX_PATH);
    require(length && length < MAX_PATH, "Windows directory");
    wstring env = L"APPDATA=" + cwd.wstring() + L'\0' + L"LOCALAPPDATA=" + cwd.wstring() + L'\0';
    fs::path storage;
    if (readOnlyStorage(mode)) {
        storage = storageFixture(sid, directory.filename().wstring(), mode == "readonly-profileless");
        env += L"RENKAN_PROBE_AC=" + storage.wstring() + L'\0';
        if (protectedStorage(mode)) {
            AcFolders folders;
            if (!protectProfileStorage(storage, directory.filename().wstring(), sid, folders)) {
                std::cout << "AC DACL error=set AC DACL " << ERROR_ACCESS_DENIED << "\n";
                return;
            }
            if (folders.count) env += L"RENKAN_PROBE_AC_CHILDREN=" + folders.paths + L'\0';
            std::cout << "AC DACL=protected\n";
        }
    }
    if (mode == "jvm-diagnostic") env += wstring(L"RENKAN_PROBE_BAD_OPTION=1") + L'\0';
    if (loweredMode(mode)) {
        env += wstring(L"RENKAN_PROBE_LOWERED=") + (mode == "lowered" ? L"jvm" : L"native") + L'\0';
        env += L"RENKAN_PROBE_CANARY=" + fixtureId(request) + L'\0';
    }
    if (traceMode(mode)) {
        env += wstring(L"RENKAN_PROBE_TRACE=1") + L'\0';
        wchar_t deny[1024];
        auto size = GetEnvironmentVariableW(L"RENKAN_TRACE_DENY", deny, 1024);
        require(size < 1024, "trace deny path");
        if (size) env += L"RENKAN_PROBE_TRACE_DENY=" + wstring(deny, size) + L'\0';
    }
    env += wstring(L"SystemRoot=") + system + L'\0' + L"TEMP=" + cwd.wstring() + L'\0'
           + L"TMP=" + cwd.wstring() + L'\0' + L"USERPROFILE=" + cwd.wstring() + L'\0';
    wchar_t command[] = L"bootstrap.exe";
    Handle held;
    if (mode == "blocked") {
        held = own(CreateFileW(exe.c_str(), GENERIC_READ, 0, nullptr, OPEN_EXISTING, 0, nullptr), "hold executable");
    }
    if (mode == "readonly-profileless") {
        require(fs::is_regular_file(exe) && fs::is_directory(cwd), "missing profileless launch paths");
    }
    Handle lowering;
    if (loweredMode(mode)) lowering = impersonationToken(exe, cwd, env, sid, registrySid.get());
    PROCESS_INFORMATION pi{};
    check(CreateProcessW(exe.c_str(), command, nullptr, nullptr, TRUE, DETACHED_PROCESS | CREATE_SUSPENDED |
              CREATE_UNICODE_ENVIRONMENT | EXTENDED_STARTUPINFO_PRESENT, env.data(), cwd.c_str(),
              &info.StartupInfo, &pi), "create suspended");
    Handle process(pi.hProcess), thread(pi.hThread);
    try {
        require(mode != "blocked", "executable lock ignored");
        inject(mode, "assignment");
        verify(pi.hProcess, owner, sid, pipes[0], pipes[1], cap.Sid, lpac);
        if (lowering) {
            impersonate(pi.hThread, lowering.get(), sid, registrySid.get());
            lowering.reset();
        }
        data.child.reset();
        control.child.reset();
        if (mode == "suspended" || mode == "sid-suspended") barrier(pi.dwProcessId);
        require(ResumeThread(pi.hThread) == 1, "resume");
        std::cout << "resumed\n";
        if (mode == "ac-resumed") barrier(pi.dwProcessId);
        exchange(control, data, mode, request, pi.dwProcessId, pi.hProcess, directory);
    } catch (...) {
        reap(owner, pi.hProcess);
        if (mode == "scratch" || mode == "after-reply") reportScratchSize(directory);
        throw;
    }
    reap(owner, pi.hProcess);
    if (mode == "registry-survey") copySurvey(directory);
    if (mode == "readonly-profileless") {
        std::cout << "AC folder=" << (fs::is_directory(storage) ? "present" : "absent") << "\n";
    }
}

int wmain(int argc, wchar_t** argv) try {
    SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX);
    require(argc >= 2, "mode");
    auto mode = fs::path(argv[1]).string();
    if (mode == "normal") {
        BOOL enclosed;
        check(IsProcessInJob(GetCurrentProcess(), nullptr, &enclosed), "query enclosing job");
        std::cout << "enclosing job=" << (enclosed ? 1 : 0) << std::endl;
    }
    wchar_t path[MAX_PATH];
    auto length = GetModuleFileNameW(nullptr, path, MAX_PATH);
    require(length && length < MAX_PATH, "launcher path");
    auto root = fs::path(path).parent_path();
    auto lock = own(CreateFileW((root / "lock").c_str(), GENERIC_WRITE, 0, nullptr, OPEN_ALWAYS, 0, nullptr), "lock");
    auto sessions = root / "sessions";
    fs::create_directory(sessions);
    recover(sessions);
    bool fixture = mode == "check" || mode == "lpac" || loweredMode(mode);
    require(argc == (fixture ? 3 : 2), "unexpected arguments");
    if (mode == "recover") return 0;
    require(fixture || mode == "normal" || mode == "kill" || mode == "timeout" || mode == "scratch" ||
            mode == "oversize" || mode == "suspended" || mode == "stall" || mode == "readonly-file" ||
            mode == "after-reply" || readOnlyStorage(mode) || mode == "sid-suspended" || mode == "fail-profile" ||
            mode == "fail-acl" || mode == "fail-job" || mode == "fail-attributes" || mode == "fail-assignment" ||
            mode == "jvm-diagnostic" || mode == "unframed" || mode == "crash" || mode == "lpac-empty" ||
            mode == "printing" || mode == "blocked" || mode == "registry-survey" || traceMode(mode),
            "unknown probe");
    string request = (mode == "kill" || mode == "timeout" ? "stall" : mode) + "\n";
    if (readOnlyStorage(mode)) request = "readonly\n";
    if (fixture) {
        std::ifstream stream(fs::path(argv[2]), std::ios::binary);
        char bytes[8193];
        stream.read(bytes, sizeof(bytes));
        require(stream.eof() && stream.gcount() && stream.gcount() < sizeof(bytes), "fixture length");
        request.assign(bytes, size_t(stream.gcount()));
    }
    auto name = uniqueName();
    if (mode == "readonly-profileless" || mode == "sid-suspended") name += L".sid";
    auto session = sessions / name;
    privateDirectory(session);
    try {
        auto sid = prepare(root, session, mode);
        if (fixture) grantRegistryCanary(request, sid.get(), loweredMode(mode));
        launch(session, sid.get(), mode, request);
    } catch (...) {
        cleanup(session);
        throw;
    }
    cleanup(session);
    return 0;
} catch (const std::exception& error) {
    std::cerr << "refused: " << error.what() << "\n";
    return 1;
}

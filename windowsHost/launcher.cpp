#include "job.h"
#include "relay.h"
#include "probe/lower.h"
#include <atomic>
#include <cstdio>
#include <cwchar>
#include <fstream>
#include <future>
#include <thread>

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

    Channel(HANDLE owner, bool send, DWORD buffer = 8192) : job(owner) {
        auto name = L"\\\\.\\pipe\\" + uniqueName();
        parent = own(CreateNamedPipeW(name.c_str(), FILE_FLAG_FIRST_PIPE_INSTANCE | FILE_FLAG_OVERLAPPED |
                          (send ? PIPE_ACCESS_OUTBOUND : PIPE_ACCESS_INBOUND), PIPE_REJECT_REMOTE_CLIENTS,
                          1, buffer, buffer, 0, nullptr), "private pipe");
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


// ---- Helper mode ----
//
// Starts the desktop source helper, which runs extension code, under the lowered token with read-only scratch
// and a protected AC folder, and relays its two pipes to Renkan through this launcher's standard input and output.
// Standard output carries nothing but the helper's frames: the launcher's own lines go to standard error. Before
// resuming the helper the launcher waits for Renkan to take its own handle to it, so Renkan can confirm its exit.
// While the helper runs, and once it ended, the launcher checks it from outside and ends it on the first failure.
// It holds a handle to Renkan's process from its start and ends the helper as soon as Renkan is gone, whatever
// the relays are blocked in.

namespace helper {

constexpr DWORD relayChunk = 64 * 1024;
constexpr ULONGLONG resumeMillis = 10000, scanMillis = 1000, gracefulMillis = 2000, drainMillis = 1000;
constexpr auto scanLimit = std::chrono::seconds(5);

struct Moved {
    enum State { Bytes, Ended, Stopped } state;
    DWORD bytes;
};

bool pipeEnded(DWORD error) {
    return error == ERROR_BROKEN_PIPE || error == ERROR_NO_DATA || error == ERROR_PIPE_NOT_CONNECTED;
}

// Runs one overlapped transfer on a pipe's own end and waits for it, or for stop.
Moved transfer(HANDLE pipe, bool write, BYTE* bytes, DWORD size, HANDLE stop) {
    auto event = own(CreateEventW(nullptr, TRUE, FALSE, nullptr), "relay event");
    OVERLAPPED op{};
    op.hEvent = event.get();
    DWORD done = 0;
    BOOL ok = write ? WriteFile(pipe, bytes, size, &done, &op) : ReadFile(pipe, bytes, size, &done, &op);
    if (ok) return {Moved::Bytes, done};
    DWORD error = GetLastError();
    if (pipeEnded(error)) return {Moved::Ended, 0};
    require(error == ERROR_IO_PENDING, "relay transfer", error);
    HANDLE waits[] = {event.get(), stop};
    if (WaitForMultipleObjects(2, waits, FALSE, INFINITE) != WAIT_OBJECT_0) {
        CancelIoEx(pipe, &op);
        if (WaitForSingleObject(event.get(), 1000) != WAIT_OBJECT_0) ExitProcess(3);
        // Bytes the transfer moved before it was cancelled still count.
        if (GetOverlappedResult(pipe, &op, &done, FALSE) && done) return {Moved::Bytes, done};
        return {Moved::Stopped, 0};
    }
    if (GetOverlappedResult(pipe, &op, &done, FALSE)) return {Moved::Bytes, done};
    error = GetLastError();
    require(pipeEnded(error), "relay completion", error);
    return {Moved::Ended, 0};
}

Handle manualEvent(const char* what) {
    return own(CreateEventW(nullptr, TRUE, FALSE, nullptr), what);
}

// Copies Renkan's input to the helper's input pipe and the helper's output pipe to Renkan's output, counting both, and
// counting apart what of the helper's output reached Renkan. readToEnd says the helper's output ended at its end, not
// because a read failed or was stopped.
struct Link {
    HANDLE control, data;
    Handle stopForward = manualEvent("relay stop"), stopBackward = manualEvent("relay stop");
    Handle inputEnded = manualEvent("input ended"), outputEnded = manualEvent("output ended");
    Handle drained = manualEvent("output drained");
    // Set once the launcher's first scan of the helper finished. Until then nothing the helper wrote reaches Renkan,
    // which sends nothing before the helper's hello, so the helper waits while that scan looks at it.
    Handle scannedOnce = manualEvent("first scan");
    std::atomic<unsigned long long> toHelper{0}, fromHelper{0}, delivered{0};
    std::atomic<bool> readToEnd{false};
    std::thread forward, backward;

    Link(HANDLE controlPipe, HANDLE dataPipe) : control(controlPipe), data(dataPipe) {}

    void start() {
        forward = std::thread([this] { forwardAll(); });
        backward = std::thread([this] { backwardAll(); });
    }

    void forwardAll() {
        try {
            std::vector<BYTE> buffer(relayChunk);
            HANDLE in = GetStdHandle(STD_INPUT_HANDLE);
            for (;;) {
                DWORD read = 0;
                if (!ReadFile(in, buffer.data(), relayChunk, &read, nullptr) || !read) break;
                for (DWORD at = 0; at < read;) {
                    auto moved = transfer(control, true, buffer.data() + at, read - at, stopForward.get());
                    if (moved.state != Moved::Bytes) {
                        SetEvent(inputEnded.get());
                        return;
                    }
                    at += moved.bytes;
                    toHelper += moved.bytes;
                }
            }
        } catch (...) {
        }
        SetEvent(inputEnded.get());
    }

    // Reads everything the helper writes and counts it, also once Renkan's end is gone and nothing is delivered.
    void backwardAll() {
        try {
            std::vector<BYTE> buffer(relayChunk);
            HANDLE out = GetStdHandle(STD_OUTPUT_HANDLE);
            bool delivering = true, released = false;
            for (;;) {
                auto moved = transfer(data, false, buffer.data(), relayChunk, stopBackward.get());
                if (moved.state == Moved::Ended) readToEnd = true;
                if (moved.state != Moved::Bytes) break;
                fromHelper += moved.bytes;
                if (!released) {
                    HANDLE gates[] = {scannedOnce.get(), stopBackward.get()};
                    WaitForMultipleObjects(2, gates, FALSE, INFINITE);
                    released = true;
                }
                for (DWORD at = 0; delivering && at < moved.bytes;) {
                    DWORD written = 0;
                    if (!WriteFile(out, buffer.data() + at, moved.bytes - at, &written, nullptr) || !written) {
                        delivering = false;
                        SetEvent(outputEnded.get());
                    }
                    at += written;
                    delivered += written;
                }
            }
        } catch (...) {
        }
        SetEvent(drained.get());
    }

    // Ends both threads. What the helper wrote is drained first, for at most drainMillis.
    void finish() {
        SetEvent(scannedOnce.get());
        if (WaitForSingleObject(drained.get(), DWORD(drainMillis)) != WAIT_OBJECT_0) {
            SetEvent(stopBackward.get());
            // Its write to Renkan's output blocks while Renkan does not read.
            while (WaitForSingleObject(drained.get(), 10) == WAIT_TIMEOUT) CancelSynchronousIo(backward.native_handle());
        }
        backward.join();
        SetEvent(stopForward.get());
        // Its read of Renkan's input blocks until Renkan writes or closes it.
        while (WaitForSingleObject(inputEnded.get(), 10) == WAIT_TIMEOUT) CancelSynchronousIo(forward.native_handle());
        forward.join();
    }
};

// A handle to the process that started the launcher, which is Renkan, taken before anything else. It must have
// started strictly before the launcher and still run, so a process that later got Renkan's ID is never taken for it.
// One that started in the same tick as the launcher cannot be told apart from such a process, so it is refused too.
Handle openParent() {
    auto snapshot = own(CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0), "process snapshot");
    PROCESSENTRY32W entry{sizeof(entry)};
    DWORD self = GetCurrentProcessId(), parentId = 0;
    for (BOOL more = Process32FirstW(snapshot.get(), &entry); more; more = Process32NextW(snapshot.get(), &entry)) {
        if (entry.th32ProcessID == self) {
            parentId = entry.th32ParentProcessID;
            break;
        }
    }
    require(parentId != 0, "find Renkan");
    auto parent = own(OpenProcess(SYNCHRONIZE | PROCESS_QUERY_LIMITED_INFORMATION, FALSE, parentId), "open Renkan");
    FILETIME parentStart, selfStart, exited, kernel, user;
    check(GetProcessTimes(parent.get(), &parentStart, &exited, &kernel, &user), "Renkan's start time");
    check(GetProcessTimes(GetCurrentProcess(), &selfStart, &exited, &kernel, &user), "launcher start time");
    auto ticks = [](const FILETIME& time) { return (ULONGLONG(time.dwHighDateTime) << 32) | time.dwLowDateTime; };
    require(relay::startedBefore(ticks(parentStart), ticks(selfStart)), "Renkan did not start before the launcher");
    require(WaitForSingleObject(parent.get(), 0) == WAIT_TIMEOUT, "Renkan is gone");
    return parent;
}

// Waits for the one byte Renkan sends once it holds its own handle to the suspended helper.
void awaitResume(HANDLE parent) {
    HANDLE in = GetStdHandle(STD_INPUT_HANDLE);
    auto deadline = GetTickCount64() + resumeMillis;
    for (;;) {
        DWORD available = 0;
        check(PeekNamedPipe(in, nullptr, 0, nullptr, &available, nullptr), "wait for Renkan");
        if (available) break;
        require(GetTickCount64() < deadline, "Renkan did not take the helper");
        require(WaitForSingleObject(parent, 10) == WAIT_TIMEOUT, "Renkan is gone");
    }
    char ack = 0;
    DWORD read = 0;
    check(ReadFile(in, &ack, 1, &read, nullptr), "read Renkan's answer");
    require(read == 1 && ack == relay::resumeAck, "Renkan's answer");
}

// The object types of handles, by the index Windows gives each type. The indices hold for the whole system.
struct Types {
    ULONG key = ~0u, token = ~0u, file = ~0u;
};

std::vector<lower::HandleEntry> handleTable(HANDLE process) {
    std::vector<BYTE> buffer(64 * 1024);
    for (int attempt = 0; attempt < 8; ++attempt) {
        ULONG needed = 0;
        NTSTATUS status = NtQueryInformationProcess(process, PROCESSINFOCLASS(lower::processHandleInformation),
                                                    buffer.data(), ULONG(buffer.size()), &needed);
        if (status == lower::lengthMismatch) {
            auto next = lower::grownSize(buffer.size(), needed);
            require(next != 0, "handle table size");
            buffer.resize(next);
            continue;
        }
        require(status >= 0, "handle table", DWORD(status));
        constexpr size_t header = offsetof(lower::HandleSnapshot, entries);
        auto snapshot = reinterpret_cast<const lower::HandleSnapshot*>(buffer.data());
        require(buffer.size() >= header && snapshot->count <= (buffer.size() - header) / sizeof(lower::HandleEntry),
                "handle table length");
        return std::vector<lower::HandleEntry>(snapshot->entries, snapshot->entries + snapshot->count);
    }
    require(false, "handle table size");
    return {};
}

// Learns the indices from handles of each type that the launcher opens itself.
Types ownTypes() {
    HKEY key;
    auto status = RegOpenKeyExW(HKEY_CURRENT_USER, L"Software", 0, KEY_READ, &key);
    require(!status, "open a key", status);
    std::unique_ptr<HKEY__, decltype(&RegCloseKey)> keyHandle(key, RegCloseKey);
    HANDLE raw;
    check(OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &raw), "open a token");
    Handle token(raw);
    wchar_t path[MAX_PATH];
    auto length = GetModuleFileNameW(nullptr, path, MAX_PATH);
    require(length && length < MAX_PATH, "launcher path");
    auto file = own(CreateFileW(path, FILE_READ_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                                nullptr, OPEN_EXISTING, 0, nullptr), "open a file");
    Types types;
    for (const auto& entry : handleTable(GetCurrentProcess())) {
        if (entry.value == reinterpret_cast<HANDLE>(key)) types.key = entry.type;
        if (entry.value == token.get()) types.token = entry.type;
        if (entry.value == file.get()) types.file = entry.type;
    }
    require(types.key != ~0u && types.token != ~0u && types.file != ~0u && types.key != types.token &&
            types.key != types.file && types.token != types.file, "handle types");
    return types;
}

// What one look at the running helper found. refused names the first thing it found against the helper, and one
// Renkan's process ended during, which parentGone marks. unseen names the first thing it could not look at, which
// a helper that ended while it looked explains.
struct Scan {
    unsigned threads = 0, impersonating = 0, handles = 0, keys = 0, tokens = 0, capable = 0, pipes = 0, otherPipes = 0;
    unsigned canaries = 0, denied = 0;
    bool parentGone = false;
    string refused, unseen;
};

// What one scan works on, all of it its own: handles it duplicated and a copy of the session's SID. A scan that runs
// past its deadline is left behind while the launcher closes its own handles and frees the SID. Its copy of the output
// pipe's end then keeps that pipe open, so the launcher drains it for drainMillis and no longer.
struct ScanInput {
    Handle process, controlEnd, dataEnd;
    // Set once the scan's result is ready, so the launcher can wait on it and on Renkan's process together.
    Handle done = manualEvent("scan done");
    DWORD pid = 0;
    DWORD stallMillis = 0;
    std::vector<BYTE> sid;
    Types types;
    std::vector<relay::Target> targets;
    // What the scan found against the helper, as it found it, which the launcher keeps however its wait ends.
    relay::FoundSoFar found;
};

Handle duplicated(HANDLE source) {
    HANDLE copy;
    check(DuplicateHandle(GetCurrentProcess(), source, GetCurrentProcess(), &copy, 0, FALSE, DUPLICATE_SAME_ACCESS),
          "copy a handle for a scan");
    return Handle(copy);
}

std::vector<BYTE> copiedSid(PSID sid) {
    std::vector<BYTE> copy(GetLengthSid(sid));
    check(CopySid(DWORD(copy.size()), copy.data(), sid), "copy the SID for a scan");
    return copy;
}

DWORD reach(const relay::Target& target);

// How many canaries were tried under an impersonation copy of the helper's primary token, how many were denied, and
// why the check fails, if it does. The launcher must reach each itself, so a denial is the token's doing and not a
// missing target.
struct CanaryResult {
    unsigned checked = 0, denied = 0;
    string refused;
};

CanaryResult canaryCheck(HANDLE process, const std::vector<relay::Target>& targets) {
    CanaryResult result;
    result.checked = unsigned(targets.size());
    for (const auto& target : targets) {
        if (auto error = reach(target)) {
            result.refused = "canary unreachable " + std::to_string(error);
            return result;
        }
    }
    HANDLE raw;
    check(OpenProcessToken(process, TOKEN_DUPLICATE | TOKEN_QUERY, &raw), "helper token");
    Handle primary(raw);
    HANDLE copy;
    check(DuplicateTokenEx(raw, TOKEN_IMPERSONATE | TOKEN_QUERY, nullptr, SecurityImpersonation, TokenImpersonation,
                           &copy), "copy helper token");
    Handle impersonation(copy);
    std::vector<DWORD> results(targets.size(), ERROR_BAD_IMPERSONATION_LEVEL);
    std::thread([&] {
        if (!SetThreadToken(nullptr, impersonation.get())) return;
        SECURITY_IMPERSONATION_LEVEL level{};
        DWORD size;
        if (GetTokenInformation(GetCurrentThreadToken(), TokenImpersonationLevel, &level, sizeof(level), &size) &&
            level == SecurityImpersonation) {
            for (size_t i = 0; i < targets.size(); ++i) results[i] = reach(targets[i]);
        }
        RevertToSelf();
    }).join();
    result.denied = unsigned(std::count(results.begin(), results.end(), DWORD(ERROR_ACCESS_DENIED)));
    if (result.denied != result.checked) result.refused = "canary reached";
    return result;
}

// Checks the helper's token, each of its threads, its handle table and, when there are any, the canaries from
// outside. The scan's pipe ends are duplicates of the launcher's own handles to the helper's ends of its pipes, the
// only pipes it may hold.
Scan scan(ScanInput& input) {
    // A helper that ends cuts the stall short, so the scan's copies of the helper's pipe ends close soon after it.
    if (input.stallMillis) WaitForSingleObject(input.process.get(), input.stallMillis);
    Scan found;
    auto refuse = [&](const string& why) {
        if (why.empty()) return;
        input.found.refuse(why);
        if (found.refused.empty()) found.refused = why;
    };
    auto unseen = [&](const string& why) {
        if (found.unseen.empty()) found.unseen = why;
    };
    HANDLE process = input.process.get(), controlEnd = input.controlEnd.get(), dataEnd = input.dataEnd.get();
    auto sid = PSID(const_cast<BYTE*>(input.sid.data()));
    auto pid = input.pid;
    auto types = input.types;
    HANDLE raw;
    if (!OpenProcessToken(process, TOKEN_QUERY, &raw)) {
        unseen("open token " + std::to_string(GetLastError()));
        return found;
    }
    Handle token(raw);
    auto app = tokenInfo(raw, TokenIsAppContainer);
    auto container = tokenInfo(raw, TokenAppContainerSid);
    auto il = tokenInfo(raw, TokenIntegrityLevel);
    auto capabilities = tokenInfo(raw, TokenCapabilities);
    auto actual = reinterpret_cast<TOKEN_APPCONTAINER_INFORMATION*>(container.data())->TokenAppContainer;
    if (!*reinterpret_cast<DWORD*>(app.data()) || !actual || !EqualSid(actual, sid) ||
        !IsWellKnownSid(reinterpret_cast<TOKEN_MANDATORY_LABEL*>(il.data())->Label.Sid, WinLowLabelSid) ||
        reinterpret_cast<TOKEN_GROUPS*>(capabilities.data())->GroupCount != 0) {
        refuse("token");
    }

    auto snapshot = CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0);
    if (snapshot == INVALID_HANDLE_VALUE) {
        unseen("thread snapshot " + std::to_string(GetLastError()));
        return found;
    }
    Handle threads(snapshot);
    THREADENTRY32 entry{sizeof(entry)};
    BOOL more = Thread32First(snapshot, &entry);
    for (; more; more = Thread32Next(snapshot, &entry)) {
        if (entry.th32OwnerProcessID != pid) continue;
        HANDLE opened = OpenThread(THREAD_QUERY_LIMITED_INFORMATION, FALSE, entry.th32ThreadID);
        if (!opened) {
            // A thread that ended since the snapshot is gone.
            if (GetLastError() != ERROR_INVALID_PARAMETER) unseen("open thread " + std::to_string(GetLastError()));
            continue;
        }
        Handle thread(opened);
        ++found.threads;
        HANDLE impersonation;
        if (OpenThreadToken(opened, TOKEN_QUERY, TRUE, &impersonation)) {
            CloseHandle(impersonation);
            ++found.impersonating;
        } else if (GetLastError() == ERROR_ACCESS_DENIED) {
            // Windows reports a missing token before it checks access, so a denial shows there is one.
            ++found.impersonating;
        } else if (GetLastError() != ERROR_NO_TOKEN) {
            unseen("thread token " + std::to_string(GetLastError()));
        }
    }
    // The walk ends only when the snapshot has no more threads. Anything else leaves threads unseen.
    if (DWORD ended = GetLastError(); ended != ERROR_NO_MORE_FILES) unseen("thread walk " + std::to_string(ended));
    if (!found.threads) unseen("no threads");
    if (found.impersonating) refuse("impersonating thread");

    for (const auto& handle : handleTable(process)) {
        ++found.handles;
        if (handle.type == types.key) {
            ++found.keys;
            continue;
        }
        if (handle.type != types.token && handle.type != types.file) continue;
        const bool isToken = handle.type == types.token;
        HANDLE copy;
        if (!DuplicateHandle(process, handle.value, GetCurrentProcess(), &copy, isToken ? TOKEN_QUERY : 0, FALSE,
                             isToken ? 0 : DUPLICATE_SAME_ACCESS)) {
            // A handle the helper closed since the table was read is gone.
            if (GetLastError() != ERROR_INVALID_HANDLE) unseen("duplicate handle " + std::to_string(GetLastError()));
            continue;
        }
        Handle duplicate(copy);
        if (isToken) {
            ++found.tokens;
            alignas(8) BYTE groups[4096];
            DWORD size;
            if (!GetTokenInformation(copy, TokenCapabilities, groups, sizeof(groups), &size) ||
                reinterpret_cast<TOKEN_GROUPS*>(groups)->GroupCount) {
                ++found.capable;
            }
        } else if (CompareObjectHandles(copy, controlEnd) || CompareObjectHandles(copy, dataEnd)) {
            ++found.pipes;
        } else {
            SetLastError(NO_ERROR);
            DWORD type = GetFileType(copy);
            // FILE_TYPE_UNKNOWN is also what a failed query returns, which says nothing of the handle.
            if (type == FILE_TYPE_UNKNOWN && GetLastError() != NO_ERROR) unseen("file type " + std::to_string(GetLastError()));
            if (type == FILE_TYPE_PIPE) ++found.otherPipes;
        }
    }
    if (found.keys) refuse("registry handles");
    if (found.capable) refuse("capable tokens");
    if (found.otherPipes) refuse("pipes or sockets");
    if (!input.targets.empty()) {
        auto canaries = canaryCheck(process, input.targets);
        found.canaries = canaries.checked;
        found.denied = canaries.denied;
        refuse(canaries.refused);
    }
    return found;
}

// Runs scan on a thread of its own, within scanLimit, so a query that blocks cannot hold up the launcher. What the
// scan uses it owns, so one left behind after its deadline touches nothing the launcher closes or frees. It waits on
// parent, Renkan's process, on the helper and on the scan together, so Renkan's death or the helper's end ends the
// wait at once, however long the scan would still take. Only the test build sets stallMillis, through RENKAN_HELPER_SCAN_STALL_MILLIS, to hold a scan back.
Scan scanWithin(HANDLE process, DWORD pid, PSID sid, Types types, HANDLE controlEnd, HANDLE dataEnd,
                const std::vector<relay::Target>& targets, HANDLE parent, DWORD stallMillis) {
    Scan found;
    std::shared_ptr<ScanInput> input;
    try {
        input = std::make_shared<ScanInput>();
        input->process = duplicated(process);
        input->controlEnd = duplicated(controlEnd);
        input->dataEnd = duplicated(dataEnd);
        input->pid = pid;
        input->stallMillis = stallMillis;
        input->sid = copiedSid(sid);
        input->types = types;
        input->targets = targets;
    } catch (const std::exception& error) {
        found.refused = string("scan ") + error.what();
        return found;
    }
    std::packaged_task<Scan()> task([input] { return scan(*input); });
    auto result = task.get_future();
    if (stallMillis) std::cerr << "helper scan stalling" << std::endl;
    std::thread([task = std::move(task), input]() mutable {
        task();
        SetEvent(input->done.get());
    }).detach();
    HANDLE waits[] = {input->done.get(), parent, process};
    DWORD which = WaitForMultipleObjects(3, waits, FALSE, DWORD(std::chrono::milliseconds(scanLimit).count()));
    DWORD waitError = which == WAIT_FAILED ? GetLastError() : 0;
    bool ready = result.wait_for(std::chrono::seconds(0)) == std::future_status::ready;
    auto wait = relay::scanWait(which == WAIT_OBJECT_0 + 1, which == WAIT_OBJECT_0 + 2, ready);
    string thrown;
    if (wait == relay::ScanWait::Finished) {
        try {
            return result.get();
        } catch (const std::exception& error) {
            thrown = *error.what() ? error.what() : "failed";
        }
    }
    // The launcher ends the helper and Renkan's output now, not once the scan would, and keeps what it found.
    auto kept = relay::keep(wait, input->found, thrown);
    found.refused = kept.refused;
    found.unseen = kept.unseen;
    found.parentGone = kept.parentGone;
    if (wait == relay::ScanWait::Failed && which != WAIT_TIMEOUT && found.refused == "scan timeout") {
        found.refused = "scan wait " + std::to_string(waitError);
    }
    return found;
}

// How long tests ask each scan to wait before it looks, at most a minute. Only the test build, compiled with
// RENKAN_LAUNCHER_TEST_HOOKS, reads it. The launcher Renkan ships ignores it, whoever sets it.
DWORD scanStall() {
#ifndef RENKAN_LAUNCHER_TEST_HOOKS
    return 0;
#else
    wchar_t text[16];
    SetLastError(ERROR_SUCCESS);
    DWORD size = GetEnvironmentVariableW(L"RENKAN_HELPER_SCAN_STALL_MILLIS", text, 16);
    if (!size) {
        require(GetLastError() == ERROR_ENVVAR_NOT_FOUND, "scan stall");
        return 0;
    }
    require(size < 16, "scan stall length");
    wchar_t* end = nullptr;
    auto millis = wcstoul(text, &end, 10);
    require(end == text + size && millis <= 60000, "scan stall");
    return DWORD(millis);
#endif
}

std::vector<relay::Target> canaryTargets() {
    std::vector<wchar_t> text(relay::maxTargetText + 1);
    SetLastError(ERROR_SUCCESS);
    DWORD size = GetEnvironmentVariableW(L"RENKAN_HELPER_CANARIES", text.data(), DWORD(text.size()));
    if (!size) {
        require(GetLastError() == ERROR_ENVVAR_NOT_FOUND, "canary list");
        return {};
    }
    require(size < text.size(), "canary list length");
    std::vector<relay::Target> targets;
    require(relay::parseTargets(wstring(text.data(), size), targets), "canary list");
    return targets;
}

// A volatile key below HKCU\Software that only a token holding registryRead, or the user, can read. It stands in for
// the system and user keys the capability opens, so denying it shows the helper's token lost the capability.
struct RegistryCanary {
    HKEY software = nullptr;
    wstring name;

    RegistryCanary(const wstring& session, PSID capability) : name(L"Renkan-helper-" + session.substr(12, 32)) {
        auto status = RegOpenKeyExW(HKEY_CURRENT_USER, L"Software", 0, KEY_CREATE_SUB_KEY, &software);
        require(!status, "open registry canary parent", status);
        try {
            auto user = tokenInfo(GetCurrentProcessToken(), TokenUser);
            auto owner = sidText(reinterpret_cast<TOKEN_USER*>(user.data())->User.Sid);
            RegCloseKey(createCanary(software, name.c_str(), L"D:P(A;CI;KA;;;" + owner + L")(A;CI;KR;;;" +
                                                             sidText(capability) + L")"));
        } catch (...) {
            RegCloseKey(software);
            throw;
        }
    }
    ~RegistryCanary() {
        RegDeleteKeyW(software, name.c_str());
        RegCloseKey(software);
    }
    RegistryCanary(const RegistryCanary&) = delete;
    RegistryCanary& operator=(const RegistryCanary&) = delete;
};

DWORD reach(const relay::Target& target) {
    if (target.registry) {
        HANDLE key;
        auto status = lower::openKey(L"\\REGISTRY\\USER\\" + lower::userSid() + L"\\" + target.path, KEY_QUERY_VALUE, key);
        if (!status) CloseHandle(key);
        return DWORD(status);
    }
    HANDLE file = CreateFileW(target.path.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                              nullptr, OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS, nullptr);
    if (file == INVALID_HANDLE_VALUE) return GetLastError();
    CloseHandle(file);
    return ERROR_SUCCESS;
}

void treeInto(const fs::path& root, const wstring& prefix, unsigned depth, std::vector<relay::Entry>& entries) {
    WIN32_FIND_DATAW item;
    HANDLE find = FindFirstFileExW((prefix.empty() ? root / L"*" : root / prefix / L"*").c_str(), FindExInfoBasic, &item,
                                   FindExSearchNameMatch, nullptr, 0);
    if (find == INVALID_HANDLE_VALUE) {
        require(GetLastError() == ERROR_FILE_NOT_FOUND, "list folder", GetLastError());
        return;
    }
    std::unique_ptr<void, decltype(&FindClose)> closing(find, FindClose);
    do {
        wstring name = item.cFileName;
        if (name == L"." || name == L"..") continue;
        auto path = prefix.empty() ? name : prefix + L"\\" + name;
        require(entries.size() < relay::maxTreeEntries, "folder snapshot size");
        entries.push_back({path, (ULONGLONG(item.nFileSizeHigh) << 32) | item.nFileSizeLow,
                           (ULONGLONG(item.ftLastWriteTime.dwHighDateTime) << 32) | item.ftLastWriteTime.dwLowDateTime,
                           item.dwFileAttributes});
        if ((item.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) && !(item.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT)) {
            require(depth < relay::maxTreeDepth, "folder snapshot depth");
            treeInto(root, path, depth + 1, entries);
        }
    } while (FindNextFileW(find, &item));
    require(GetLastError() == ERROR_NO_MORE_FILES, "list folder", GetLastError());
}

// Every entry below root with its size, last write and attributes. Reparse points are listed but not followed.
std::vector<relay::Entry> tree(const fs::path& root) {
    std::vector<relay::Entry> entries;
    treeInto(root, L"", 0, entries);
    return entries;
}

// Starts the helper in directory, the session prepare made, and supervises it until it ends or parent, Renkan's
// process, is gone. Returns the verdict's exit status: 0 when every check passed. Throws when setup fails, before
// any extension code can run.
int launch(const fs::path& directory, PSID sid, HANDLE parent) {
    auto job = makeJob("helper");
    Channel control(job.get(), true, DWORD(relay::unreadPipeBytes)), data(job.get(), false, DWORD(relay::unreadPipeBytes));
    auto registrySid = registryReadSid();
    SECURITY_CAPABILITIES security{sid, nullptr, 0, 0};
    HANDLE pipes[] = {control.child.get(), data.child.get()};
    HANDLE owner = job.get();
    DWORD policy = PROCESS_CREATION_CHILD_PROCESS_RESTRICTED;
    DWORD optOut = PROCESS_CREATION_ALL_APPLICATION_PACKAGES_OPT_OUT;
    Attributes attrs(5);
    attrs.add(PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES, security);
    attrs.add(PROC_THREAD_ATTRIBUTE_HANDLE_LIST, pipes);
    attrs.add(PROC_THREAD_ATTRIBUTE_CHILD_PROCESS_POLICY, policy);
    attrs.add(PROC_THREAD_ATTRIBUTE_JOB_LIST, owner);
    attrs.add(PROC_THREAD_ATTRIBUTE_ALL_APPLICATION_PACKAGES_POLICY, optOut);
    STARTUPINFOEXW info{};
    info.StartupInfo.cb = sizeof(info);
    info.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    info.StartupInfo.hStdInput = pipes[0];
    info.StartupInfo.hStdOutput = pipes[1];
    // No standard error: HotSpot's own writes there go nowhere and can never reach the frames.
    info.StartupInfo.hStdError = nullptr;
    info.lpAttributeList = attrs.list;
    auto cwd = directory / L"読";
    auto exe = directory / L"image\\bin\\bootstrap.exe";
    wchar_t system[MAX_PATH];
    auto length = GetWindowsDirectoryW(system, MAX_PATH);
    require(length && length < MAX_PATH, "Windows directory");
    wstring env = L"APPDATA=" + cwd.wstring() + L'\0' + L"LOCALAPPDATA=" + cwd.wstring() + L'\0' + L"SystemRoot=" +
                  system + L'\0' + L"TEMP=" + cwd.wstring() + L'\0' + L"TMP=" + cwd.wstring() + L'\0' +
                  L"USERPROFILE=" + cwd.wstring() + L'\0';
    auto name = directory.filename().wstring();
    auto storage = storageFixture(sid, name, false);
    AcFolders folders;
    // A subfolder the helper could write to, or that grants it more than the AC folder, refuses the launch.
    folders.enforce = true;
    require(protectProfileStorage(storage, name, sid, folders), "protect AC", ERROR_ACCESS_DENIED);
    auto targets = canaryTargets();
    auto stall = scanStall();
    std::unique_ptr<RegistryCanary> registryCanary;
    if (!targets.empty()) {
        registryCanary = std::make_unique<RegistryCanary>(name, registrySid.get());
        require(targets.size() < relay::maxTargets, "canary list");
        targets.push_back({true, L"Software\\" + registryCanary->name});
    }
    auto types = ownTypes();
    Handle lowering = impersonationToken(exe, cwd, env, sid, registrySid.get());
    wchar_t command[] = L"bootstrap.exe";
    PROCESS_INFORMATION pi{};
    check(CreateProcessW(exe.c_str(), command, nullptr, nullptr, TRUE, DETACHED_PROCESS | CREATE_SUSPENDED |
              CREATE_UNICODE_ENVIRONMENT | EXTENDED_STARTUPINFO_PRESENT, env.data(), cwd.c_str(),
              &info.StartupInfo, &pi), "create suspended");
    Handle process(pi.hProcess), thread(pi.hThread);
    relay::Findings findings;
    std::vector<relay::Entry> scratchBefore, storageBefore;
    Link link(control.parent.get(), data.parent.get());
    bool linked = false;
    try {
        verify(pi.hProcess, owner, sid, pipes[0], pipes[1], nullptr, true);
        impersonate(pi.hThread, lowering.get(), sid, registrySid.get());
        lowering.reset();
        scratchBefore = tree(cwd);
        storageBefore = tree(storage);
        FILETIME created, exited, kernel, user;
        check(GetProcessTimes(pi.hProcess, &created, &exited, &kernel, &user), "helper start time");
        // Renkan opens the helper by this ID and compares its start time, so it cannot take another process for it.
        std::cerr << "helper session=" << fs::path(name).string() << "\nhelper suspended pid=" << pi.dwProcessId
                  << " created=" << ((ULONGLONG(created.dwHighDateTime) << 32) | created.dwLowDateTime) << std::endl;
        awaitResume(parent);
        require(ResumeThread(pi.hThread) == 1, "resume");
        std::cerr << "helper resumed" << std::endl;
        link.start();
        linked = true;
        bool inputClosed = false;
        ULONGLONG nextScan = 0, inputDeadline = 0;
        for (;;) {
            HANDLE waits[] = {pi.hProcess, parent, link.outputEnded.get(), link.inputEnded.get()};
            DWORD which = WaitForMultipleObjects(inputClosed ? 3u : 4u, waits, FALSE, 25);
            require(which != WAIT_FAILED, "wait for the helper", GetLastError());
            auto io = query<JOBOBJECT_BASIC_AND_IO_ACCOUNTING_INFORMATION>(owner, JobObjectBasicAndIoAccountingInformation);
            if (!relay::withinRunningBound(io.IoInfo.WriteTransferCount, link.fromHelper.load())) findings.refuse("storage write");
            if (which == WAIT_OBJECT_0) break;
            // Renkan's process is gone, whether or not its pipes ended, so the helper ends now.
            if (which == WAIT_OBJECT_0 + 1) {
                std::cerr << "helper parent gone" << std::endl;
                break;
            }
            // Renkan's end of the output is gone, so nobody reads the helper any more.
            if (which == WAIT_OBJECT_0 + 2) break;
            auto now = GetTickCount64();
            if (which == WAIT_OBJECT_0 + 3) {
                // Renkan closed the helper's input. The helper reads its end and has a moment to exit.
                inputClosed = true;
                control.parent.reset();
                inputDeadline = now + gracefulMillis;
            }
            if (inputClosed && now >= inputDeadline) break;
            if (findings.refused.empty() && link.fromHelper.load() > 0 && now >= nextScan) {
                auto found = scanWithin(pi.hProcess, pi.dwProcessId, sid, types, control.child.get(), data.child.get(),
                                        targets, parent, stall);
                // A helper that is gone now may have ended while the scan looked, so what it could not see says nothing.
                bool helperGone = WaitForSingleObject(pi.hProcess, 0) == WAIT_OBJECT_0;
                findings.scanned(found.refused, found.unseen, found.parentGone, helperGone);
                SetEvent(link.scannedOnce.get());
                if (found.parentGone) {
                    std::cerr << "helper parent gone" << std::endl;
                    break;
                }
                std::cerr << "helper scan " << findings.scans << " threads=" << found.threads << " impersonating="
                          << found.impersonating << " handles=" << found.handles << " keys=" << found.keys
                          << " tokens=" << found.tokens << " capable=" << found.capable << " pipes=" << found.pipes
                          << " otherPipes=" << found.otherPipes << " canaries=" << found.canaries << " denied="
                          << found.denied << (helperGone ? " helperEnded" : "")
                          << (found.refused.empty() ? "" : " refused=" + found.refused)
                          << (found.unseen.empty() ? "" : " unseen=" + found.unseen) << std::endl;
                nextScan = now + scanMillis;
            }
            if (!findings.refused.empty()) break;
        }
    } catch (...) {
        reap(owner, pi.hProcess);
        if (linked) {
            control.child.reset();
            data.child.reset();
            link.finish();
        }
        throw;
    }
    reap(owner, pi.hProcess);
    DWORD status;
    check(GetExitCodeProcess(pi.hProcess, &status), "helper exit");
    // With the launcher's own handles to the helper's ends closed, its output ends once drained.
    control.child.reset();
    data.child.reset();
    link.finish();
    // Renkan's reader then sees its input end between frames, or not, before the launcher checks and cleans up.
    std::fflush(stdout);
    std::fclose(stdout);
    auto io = query<JOBOBJECT_BASIC_AND_IO_ACCOUNTING_INFORMATION>(owner, JobObjectBasicAndIoAccountingInformation);
    unsigned long long writes = io.IoInfo.WriteTransferCount, relayed = link.fromHelper.load();
    unsigned long long delivered = link.delivered.load();
    std::cerr << "helper exit=" << status << "\nhelper job total=" << io.BasicInfo.TotalProcesses
              << " active=" << io.BasicInfo.ActiveProcesses << " writes=" << writes << " relayed=" << relayed
              << " delivered=" << delivered << " exact=" << (writes == relayed) << " toHelper=" << link.toHelper.load()
              << " readToEnd=" << link.readToEnd.load() << "\n";
    if (io.BasicInfo.TotalProcesses != 1) findings.refuse("processes");
    findings.ended(writes, relayed, delivered, link.readToEnd.load());
    auto scratchChanges = relay::changes(scratchBefore, tree(cwd));
    auto storageChanges = relay::changes(storageBefore, tree(storage));
    std::cerr << "helper folders scratch=" << scratchChanges.size() << " AC=" << storageChanges.size() << "\n";
    if (!scratchChanges.empty() || !storageChanges.empty()) findings.refuse("folder changed");
    if (!findings.scans) findings.refuse("never scanned");
    std::cerr << "helper scans=" << findings.scans << "\nhelper verdict=" << findings.verdict() << std::endl;
    return findings.status();
}

}  // namespace helper

int wmain(int argc, wchar_t** argv) try {
    SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX);
    require(argc >= 2, "mode");
    auto mode = fs::path(argv[1]).string();
    Handle parent;
    if (helperMode(mode)) {
        // Standard output carries only the helper's frames, so the launcher's own lines go to standard error.
        std::cout.rdbuf(std::cerr.rdbuf());
        std::wcout.rdbuf(std::wcerr.rdbuf());
        parent = helper::openParent();
    }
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
    require(fixture || helperMode(mode) || mode == "normal" || mode == "kill" || mode == "timeout" || mode == "scratch" ||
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
    int status = 0;
    try {
        auto sid = prepare(root, session, mode);
        if (fixture) grantRegistryCanary(request, sid.get(), loweredMode(mode));
        if (helperMode(mode)) status = helper::launch(session, sid.get(), parent.get());
        else launch(session, sid.get(), mode, request);
    } catch (...) {
        cleanup(session);
        throw;
    }
    cleanup(session);
    if (helperMode(mode)) std::cerr << "helper profile removed" << std::endl;
    return status;
} catch (const std::exception& error) {
    std::cerr << "refused: " << error.what() << "\n";
    return 1;
}

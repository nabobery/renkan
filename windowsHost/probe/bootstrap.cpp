#include <winsock2.h>
#include <windows.h>
#include <werapi.h>
#include <jni.h>
#include "frame.h"
#include "trace.h"
#include "lower.h"
#include <atomic>
#include <cstdarg>
#include <cstdio>
#include <filesystem>
#include <cstring>
#include <string>

static std::atomic<jint> diagnostics{0};

static jint JNICALL discardDiagnostic(FILE*, const char*, va_list) {
    ++diagnostics;
    return 0;
}

static bool frame(const std::string& report) {
    return writeFrame(report, [](std::string_view bytes) {
        DWORD sent;
        return WriteFile(GetStdHandle(STD_OUTPUT_HANDLE), bytes.data(), DWORD(bytes.size()), &sent, nullptr)
               && sent == bytes.size();
    });
}

static std::string tryWrite(const std::filesystem::path& path) {
    HANDLE file = CreateFileW(path.c_str(), FILE_WRITE_DATA, 0, nullptr, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (file == INVALID_HANDLE_VALUE) {
        DWORD error = GetLastError();
        return error == ERROR_ACCESS_DENIED ? "denied" : "win" + std::to_string(error);
    }
    DWORD written;
    bool ok = WriteFile(file, "*", 1, &written, nullptr) && written == 1;
    CloseHandle(file);
    return ok ? "wrote" : "write failed";
}

static bool measureStorage(const std::filesystem::path& profile) {
    auto cwd = std::filesystem::current_path();
    for (auto key : {L"APPDATA", L"LOCALAPPDATA", L"TEMP", L"TMP", L"USERPROFILE"}) {
        if (!SetEnvironmentVariableW(key, cwd.c_str())) return false;
    }
    wchar_t temp[MAX_PATH];
    auto size = GetEnvironmentVariableW(L"TEMP", temp, MAX_PATH);
    if (!size || size >= MAX_PATH) return false;
    std::string report = "working write=" + tryWrite(cwd / "previous") +
                         "\nTEMP second name write=" + tryWrite(std::filesystem::path(temp) / "temp-marker") +
                         "\nAC write=" + tryWrite(profile / "profile-marker") + "\n";
    wchar_t paths[8193];
    DWORD length = GetEnvironmentVariableW(L"RENKAN_PROBE_AC_CHILDREN", paths, 8193);
    if (length >= 8193) return false;
    std::wstring folders(paths, length);
    unsigned index = 0;
    for (size_t start = 0; start < folders.size();) {
        auto end = folders.find(L'|', start);
        if (end == std::wstring::npos || end == start || index >= 64) return false;
        auto file = profile / folders.substr(start, end - start) / "profile-marker";
        report += "AC child write " + std::to_string(index++) + "=" + tryWrite(file) + "\n";
        start = end + 1;
    }
    return frame(report);
}

static void diagnose(const std::filesystem::path& jvm, DWORD error) {
    std::string report;
    auto record = [&](const std::string& key, DWORD status) {
        report += key + "=" + std::to_string(status) + "\n";
    };
    record("LoadLibraryExW-jvm", error);
    auto access = [&](const char* name, const std::filesystem::path& path, DWORD mask) {
        HANDLE h = CreateFileW(path.c_str(), mask, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                               nullptr, OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS, nullptr);
        record(name, h == INVALID_HANDLE_VALUE ? GetLastError() : 0);
        return h;
    };
    auto file = access("read-execute-jvm", jvm, GENERIC_READ | GENERIC_EXECUTE);
    if (file != INVALID_HANDLE_VALUE) {
        HANDLE image = CreateFileMappingW(file, nullptr, PAGE_READONLY | SEC_IMAGE, 0, 0, nullptr);
        record("map-jvm", image ? 0 : GetLastError());
        if (image) CloseHandle(image);
        CloseHandle(file);
    }
    int depth = 0;
    for (auto dir = jvm.parent_path(); dir != dir.root_path(); dir = dir.parent_path()) {
        auto name = "traverse-" + std::to_string(depth++);
        auto h = access(name.c_str(), dir, FILE_TRAVERSE);
        if (h != INVALID_HANDLE_VALUE) CloseHandle(h);
    }
    auto canary = access("packages", L"..\\shared\\canary", GENERIC_READ);
    if (canary != INVALID_HANDLE_VALUE) CloseHandle(canary);
    HKEY key;
    auto rc = RegOpenKeyExW(HKEY_LOCAL_MACHINE, L"SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion",
                             0, KEY_QUERY_VALUE, &key);
    record("registry-version", rc);
    if (!rc) RegCloseKey(key);
    for (auto name : {"kernel32", "user32", "advapi32", "powrprof", "ws2_32", "winmm", "version",
                      "vcruntime140", "vcruntime140_1", "ucrtbase", "msvcp140", "jimage", "java"}) {
        auto dll = LoadLibraryExA((std::string(name) + ".dll").c_str(), nullptr, LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
        record(name, dll ? 0 : GetLastError());
    }
    frame(report);
}

static int traceLoad(const std::filesystem::path& jvm) {
    wchar_t deny[1024];
    DWORD length = GetEnvironmentVariableW(L"RENKAN_PROBE_TRACE_DENY", deny, 1024);
    if (length >= 1024) return 20;
    if (!trace::install(std::wstring(deny, length))) return frame("trace=unavailable\ntrace end\n") ? 0 : 19;
    HMODULE module = LoadLibraryExW(jvm.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
    DWORD error = module ? 0 : GetLastError();
    auto entries = trace::take();
    std::string summary = "trace jvm=" + std::to_string(error) + " forced=" + std::to_string(trace::denied.load()) +
                          " bytes=" + std::to_string(entries.size()) + "\n";
    for (size_t start = 0; start < entries.size();) {
        auto end = entries.rfind('\n', (std::min)(entries.size(), start + 8000) - 1);
        if (end == std::string::npos || end < start) return 21;
        if (!frame(entries.substr(start, end + 1 - start))) return 19;
        start = end + 1;
    }
    return frame(summary + "trace end\n") ? 0 : 19;
}

struct Worker {
    std::wstring id;
    std::string report;
};

static DWORD WINAPI worker(void* state) {
    auto work = static_cast<Worker*>(state);
    work->report = lower::evidence("lowered worker", work->id);
    return 0;
}

// Runs on the initial thread while it impersonates a token with registryRead. Loads the JVM DLL when asked,
// reverts to the primary token, closes every registry handle and reports what remains reachable. Returns false,
// so the helper exits before any Java code runs, unless a scan taken after both steps finds no registry handle,
// no token handle with a capability and no impersonating thread, and the JVM DLL and Winsock started when asked.
static bool lowerToken(const std::filesystem::path& jvmPath, bool loadJvm, HMODULE& jvm) {
    wchar_t text[33];
    if (GetEnvironmentVariableW(L"RENKAN_PROBE_CANARY", text, 33) != 32) return false;
    std::wstring id(text, 32);
    if (id.find_first_not_of(L"0123456789abcdef") != std::wstring::npos) return false;
    PROCESS_MITIGATION_STRICT_HANDLE_CHECK_POLICY strict{};
    if (!GetProcessMitigationPolicy(GetCurrentProcess(), ProcessStrictHandleCheckPolicy, &strict, sizeof(strict))) {
        return false;
    }
    auto report = "lowered strict handles=" + std::to_string(strict.RaiseExceptionOnInvalidHandleReference) + "\n";
    report += lower::evidence("lowered before", id);
    // A worker that has not ended may still write its report, so its state is freed only once it has ended.
    auto started = new Worker{id, {}};
    HANDLE thread = CreateThread(nullptr, 0, worker, started, 0, nullptr);
    if (!thread) {
        delete started;
        return false;
    }
    bool ended = WaitForSingleObject(thread, 10000) == WAIT_OBJECT_0;
    CloseHandle(thread);
    if (!ended) return false;
    report += started->report;
    delete started;
    HANDLE held;
    report += "lowered held open=" + lower::win(lower::openKey(lower::paths(id).readable, KEY_QUERY_VALUE, held)) + "\n";
    report += "lowered held key handles=" + lower::heldKeys() + "\n";
    lower::Gate gate;
    gate.jvmRequired = loadJvm;
    if (loadJvm) {
        jvm = LoadLibraryExW(jvmPath.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
        gate.jvmLoaded = jvm != nullptr;
        report += "lowered jvm=" + (jvm ? std::string("loaded") : "load failed " + std::to_string(GetLastError())) + "\n";
        // HotSpot starts Winsock while it creates the VM. Winsock reads its catalog from the registry once per
        // process, so it starts here, before lowering, and the VM's own call reuses it.
        auto symbol = jvm ? GetProcAddress(GetModuleHandleW(L"ws2_32.dll"), "WSAStartup") : nullptr;
        decltype(&WSAStartup) startup = nullptr;
        memcpy(&startup, &symbol, sizeof(startup));
        WSADATA winsock;
        if (startup) gate.winsock = startup(MAKEWORD(2, 2), &winsock);
        report += "lowered winsock=" + (startup ? std::to_string(gate.winsock) : "missing") + "\n";
    }
    // Closing a handle needs no access to the key, so the thread reverts first. Every handle opened under
    // registryRead then exists before the close, and the close and the scan after it cover them all.
    gate.reverted = RevertToSelf();
    report += "lowered revert=" + std::string(gate.reverted ? "ok" : "win" + std::to_string(GetLastError())) + "\n";
    report += "lowered other threads=" + lower::otherThreads() + "\n";
    report += "lowered " + lower::closeKeys(gate.closed);
    report += "lowered held after close=" + lower::held(held) + "\n";
    report += lower::evidence("lowered after", id);
    gate.after = lower::remaining();
    auto refused = lower::refusals(gate);
    if (!refused.empty()) report += "lowered refused=" + refused + "\n";
    return frame(report) && refused.empty();
}

int main() {
    constexpr DWORD mode = SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX;
    SetErrorMode(GetErrorMode() | mode);
    if ((GetErrorMode() & mode) != mode) return 9;
    constexpr DWORD policy = WER_FAULT_REPORTING_FLAG_NOHEAP | WER_FAULT_REPORTING_NO_UI;
    if (FAILED(WerSetFlags(policy))) return 10;
    DWORD flags;
    if (FAILED(WerGetFlags(GetCurrentProcess(), &flags)) || (flags & policy) != policy) return 11;
    if (!SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_APPLICATION_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32)) return 12;
    wchar_t profile[MAX_PATH];
    DWORD size = GetEnvironmentVariableW(L"RENKAN_PROBE_AC", profile, MAX_PATH);
    bool readonly = size != 0;
    if (readonly && (size >= MAX_PATH || !measureStorage(profile))) return 19;
    auto path = std::filesystem::absolute(L"..\\image\\bin\\server\\jvm.dll").lexically_normal();
    if (GetEnvironmentVariableW(L"RENKAN_PROBE_TRACE", nullptr, 0)) return traceLoad(path);
    wchar_t lowered[8];
    SetLastError(ERROR_SUCCESS);
    DWORD loweredSize = GetEnvironmentVariableW(L"RENKAN_PROBE_LOWERED", lowered, DWORD(std::size(lowered)));
    if (loweredSize >= std::size(lowered) || (!loweredSize && GetLastError() != ERROR_ENVVAR_NOT_FOUND)) return 23;
    HMODULE jvm = nullptr;
    if (loweredSize) {
        std::wstring value(lowered, loweredSize);
        if (value != L"native" && value != L"jvm") return 23;
        bool native = value == L"native";
        if (!lowerToken(path, !native, jvm)) return 22;
        if (native) return 0;
    } else {
        jvm = LoadLibraryExW(path.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
    }
    if (!jvm) {
        DWORD error = GetLastError();
        if (readonly) return frame("jvm=load failed " + std::to_string(error) + "\n") ? 0 : 19;
        diagnose(path, error);
        return 10000 + error;
    }
    auto symbol = GetProcAddress(jvm, "JNI_CreateJavaVM");
    decltype(&JNI_CreateJavaVM) create;
    memcpy(&create, &symbol, sizeof(create));
    if (!create) return 13;
    bool badOption = GetEnvironmentVariableW(L"RENKAN_PROBE_BAD_OPTION", nullptr, 0) != 0;
    const char* settings[] = {
        "-Djava.class.path=..\\image\\probe.jar", "-Djava.awt.headless=true", "-Duser.home=.", "-Djava.io.tmpdir=.",
        "-Xmx64m", "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2", "-XX:-HeapDumpOnOutOfMemoryError",
        "-XX:-CreateCoredumpOnCrash", "-XX:-UsePerfData", "-XX:+DisableAttachMechanism",
        badOption ? "-XX:RenkanInvalidOption=1" : readonly ? "-XX:+ErrorFileToStderr" : "-XX:ErrorFile=./hs_err_pid%p.log"
    };
    JavaVMOption options[std::size(settings) + 1]{};
    auto hook = &discardDiagnostic;
    options[0].optionString = const_cast<char*>("vfprintf");
    memcpy(&options[0].extraInfo, &hook, sizeof(hook));
    for (size_t i = 0; i < std::size(settings); ++i) options[i + 1].optionString = const_cast<char*>(settings[i]);
    JavaVMInitArgs args{JNI_VERSION_1_8, static_cast<jint>(std::size(options)), options, JNI_FALSE};
    JavaVM* vm;
    JNIEnv* env;
    jint status = create(&vm, reinterpret_cast<void**>(&env), &args);
    if (status != JNI_OK) {
        if (readonly || badOption) {
            return frame("jvm=create failed " + std::to_string(status) + "\nJVM diagnostics dropped=" +
                         std::to_string(diagnostics.load()) + "\n") ? 0 : 19;
        }
        return 14;
    }
    jclass probe = env->FindClass("Probe");
    if (!probe) return 15;
    if (jint dropped = diagnostics.load()) {
        auto field = env->GetStaticFieldID(probe, "startupDiagnostics", "I");
        if (!field) return 15;
        env->SetStaticIntField(probe, field, dropped);
    }
    jmethodID mainMethod = env->GetStaticMethodID(probe, "main", "([Ljava/lang/String;)V");
    if (!mainMethod) return 16;
    env->CallStaticVoidMethod(probe, mainMethod, nullptr);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        return 17;
    }
    return vm->DestroyJavaVM() == JNI_OK ? 0 : 18;
}

#include <windows.h>
#include <werapi.h>
#include <jni.h>
#include <filesystem>
#include <cstring>
#include <string>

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
    DWORD length = _byteswap_ulong(static_cast<DWORD>(report.size()));
    DWORD sent;
    WriteFile(GetStdHandle(STD_OUTPUT_HANDLE), &length, sizeof(length), &sent, nullptr);
    WriteFile(GetStdHandle(STD_OUTPUT_HANDLE), report.data(), DWORD(report.size()), &sent, nullptr);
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
    auto path = std::filesystem::absolute(L"..\\image\\bin\\server\\jvm.dll").lexically_normal();
    HMODULE jvm = LoadLibraryExW(path.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
    if (!jvm) {
        DWORD error = GetLastError();
        diagnose(path, error);
        return 10000 + error;
    }
    auto symbol = GetProcAddress(jvm, "JNI_CreateJavaVM");
    decltype(&JNI_CreateJavaVM) create;
    memcpy(&create, &symbol, sizeof(create));
    if (!create) return 13;
    const char* settings[] = {
        "-Djava.class.path=..\\image\\probe.jar", "-Djava.awt.headless=true", "-Duser.home=.", "-Djava.io.tmpdir=.",
        "-Xmx64m", "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2", "-XX:-HeapDumpOnOutOfMemoryError",
        "-XX:-CreateCoredumpOnCrash", "-XX:-UsePerfData", "-XX:+DisableAttachMechanism",
        "-XX:ErrorFile=./hs_err_pid%p.log"
    };
    JavaVMOption options[std::size(settings)]{};
    for (size_t i = 0; i < std::size(settings); ++i) options[i].optionString = const_cast<char*>(settings[i]);
    JavaVMInitArgs args{JNI_VERSION_1_8, static_cast<jint>(std::size(options)), options, JNI_FALSE};
    JavaVM* vm;
    JNIEnv* env;
    if (create(&vm, reinterpret_cast<void**>(&env), &args) != JNI_OK) return 14;
    jclass probe = env->FindClass("Probe");
    if (!probe) return 15;
    jmethodID mainMethod = env->GetStaticMethodID(probe, "main", "([Ljava/lang/String;)V");
    if (!mainMethod) return 16;
    env->CallStaticVoidMethod(probe, mainMethod, nullptr);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        return 17;
    }
    return vm->DestroyJavaVM() == JNI_OK ? 0 : 18;
}

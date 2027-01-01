#include <winsock2.h>
#include <windows.h>
#include <werapi.h>
#include <jni.h>
#include "../probe/lower.h"
#include <atomic>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <iterator>

// Starts the desktop source helper in the launcher's helper mode. The launcher resumes this process with an
// impersonation token that holds registryRead on its only thread. The bootstrap loads the JVM DLL and Winsock
// under that token, reverts to the primary token, which holds no capability, closes every registry handle and
// creates the VM only when a scan taken after both steps finds none of that access left. Extension code runs
// only in that VM. Nothing here writes to the standard streams: standard output carries only the helper's
// frames, which the helper's Java code writes, and the launcher gives this process no standard error.

namespace {

std::atomic<jint> diagnostics{0};

jint JNICALL discardDiagnostic(FILE*, const char*, va_list) {
    ++diagnostics;
    return 0;
}

// The exit codes, which the launcher reports. Each names the step that refused.
enum Refusal : int {
    ErrorMode = 9,
    Reporting = 10,
    ReportingReadback = 11,
    DllDirectories = 12,
    CreateSymbol = 13,
    CreateFailed = 14,
    MainClass = 15,
    MainMethod = 16,
    MainThrew = 17,
    Destroy = 18,
    Lowering = 22,
};

// Loads the JVM and Winsock while impersonating, then lowers. Returns whether the VM may be created.
bool lowerToken(const std::filesystem::path& jvmPath, HMODULE& jvm) {
    lower::Gate gate;
    gate.jvmRequired = true;
    jvm = LoadLibraryExW(jvmPath.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
    gate.jvmLoaded = jvm != nullptr;
    if (jvm) {
        // HotSpot starts Winsock while it creates the VM. Winsock reads its catalog from the registry once per
        // process, so it starts here, before lowering, and the VM's own call reuses it.
        auto symbol = GetProcAddress(GetModuleHandleW(L"ws2_32.dll"), "WSAStartup");
        decltype(&WSAStartup) startup = nullptr;
        memcpy(&startup, &symbol, sizeof(startup));
        WSADATA winsock;
        if (startup) gate.winsock = startup(MAKEWORD(2, 2), &winsock);
    }
    // Closing a handle needs no access to its key, so the thread reverts first. Every handle opened under
    // registryRead then exists before the close, and the close and the scan after it cover them all.
    gate.reverted = RevertToSelf() != FALSE;
    lower::closeKeys(gate.closed);
    gate.after = lower::remaining();
    return lower::refusals(gate).empty();
}

}  // namespace

int main() {
    constexpr DWORD mode = SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX;
    SetErrorMode(GetErrorMode() | mode);
    if ((GetErrorMode() & mode) != mode) return ErrorMode;
    constexpr DWORD policy = WER_FAULT_REPORTING_FLAG_NOHEAP | WER_FAULT_REPORTING_NO_UI;
    if (FAILED(WerSetFlags(policy))) return Reporting;
    DWORD flags;
    if (FAILED(WerGetFlags(GetCurrentProcess(), &flags)) || (flags & policy) != policy) return ReportingReadback;
    if (!SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_APPLICATION_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32)) return DllDirectories;
    auto path = std::filesystem::absolute(L"..\\image\\bin\\server\\jvm.dll").lexically_normal();
    HMODULE jvm = nullptr;
    if (!lowerToken(path, jvm)) return Lowering;
    auto symbol = GetProcAddress(jvm, "JNI_CreateJavaVM");
    decltype(&JNI_CreateJavaVM) create = nullptr;
    memcpy(&create, &symbol, sizeof(create));
    if (!create) return CreateSymbol;
    // The heap, metaspace and code cache together stay below the job's 256 MiB of committed memory. HotSpot
    // writes no fatal error report anywhere, sends what it prints to standard error, which is no handle here,
    // and its ordinary messages reach the hook below first. Running out of memory ends the helper.
    const char* settings[] = {
        "-Djava.class.path=..\\image\\helper.jar",
        "-Djava.awt.headless=true",
        "-Duser.home=.",
        "-Djava.io.tmpdir=.",
        "-Xmx96m",
        "-XX:MaxMetaspaceSize=64m",
        "-XX:ReservedCodeCacheSize=32m",
        "-XX:MaxDirectMemorySize=16m",
        "-XX:+UseSerialGC",
        "-XX:ActiveProcessorCount=2",
        "-XX:-HeapDumpOnOutOfMemoryError",
        "-XX:+ExitOnOutOfMemoryError",
        "-XX:-CreateCoredumpOnCrash",
        "-XX:+SuppressFatalErrorMessage",
        "-XX:+DisplayVMOutputToStderr",
        "-XX:-UsePerfData",
        "-XX:+DisableAttachMechanism",
    };
    JavaVMOption options[std::size(settings) + 1]{};
    auto hook = &discardDiagnostic;
    options[0].optionString = const_cast<char*>("vfprintf");
    memcpy(&options[0].extraInfo, &hook, sizeof(hook));
    for (size_t i = 0; i < std::size(settings); ++i) options[i + 1].optionString = const_cast<char*>(settings[i]);
    JavaVMInitArgs args{JNI_VERSION_1_8, static_cast<jint>(std::size(options)), options, JNI_FALSE};
    JavaVM* vm;
    JNIEnv* env;
    if (create(&vm, reinterpret_cast<void**>(&env), &args) != JNI_OK) return CreateFailed;
    jclass host = env->FindClass("app/renkan/source/DesktopHelperHost");
    if (!host) return MainClass;
    jmethodID mainMethod = env->GetStaticMethodID(host, "main", "([Ljava/lang/String;)V");
    jclass text = env->FindClass("java/lang/String");
    jobjectArray none = text ? env->NewObjectArray(0, text, nullptr) : nullptr;
    if (!mainMethod || !none) return MainMethod;
    // The host ends the process itself once Renkan closes its input, so returning here means it failed.
    env->CallStaticVoidMethod(host, mainMethod, none);
    if (env->ExceptionCheck()) return MainThrew;
    return vm->DestroyJavaVM() == JNI_OK ? 0 : Destroy;
}

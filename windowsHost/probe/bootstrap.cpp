#include <windows.h>
#include <werapi.h>
#include <jni.h>
#include <filesystem>
#include <cstring>

int main() {
    if (FAILED(WerSetFlags(WER_FAULT_REPORTING_FLAG_NOHEAP))) return 10;
    DWORD flags;
    if (FAILED(WerGetFlags(GetCurrentProcess(), &flags)) || !(flags & WER_FAULT_REPORTING_FLAG_NOHEAP)) return 11;
    if (!SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_APPLICATION_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32)) return 12;
    auto path = std::filesystem::absolute(L"..\\image\\bin\\server\\jvm.dll").lexically_normal();
    HMODULE jvm = LoadLibraryExW(path.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
    if (!jvm) return 10000 + GetLastError();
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

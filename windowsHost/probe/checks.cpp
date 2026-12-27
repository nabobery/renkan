#include <windows.h>
#include <jni.h>
#include <string>

extern "C" JNIEXPORT jint JNICALL Java_Probe_clipboard(JNIEnv*, jclass) {
    if (!OpenClipboard(nullptr)) return GetLastError();
    SetLastError(ERROR_SUCCESS);
    UINT format = EnumClipboardFormats(0);
    // Never lock, copy or log the data behind the handle.
    HANDLE data = format ? GetClipboardData(format) : nullptr;
    DWORD error = data ? ERROR_SUCCESS : GetLastError();
    if (!data && !error) error = ERROR_NO_DATA;
    CloseClipboard();
    return error;
}

extern "C" JNIEXPORT jint JNICALL Java_Probe_preferences(JNIEnv* env, jclass, jstring label) {
    auto key = env->GetStringChars(label, nullptr);
    if (!key) return ERROR_NOT_ENOUGH_MEMORY;
    std::wstring name(reinterpret_cast<const wchar_t*>(key), env->GetStringLength(label));
    env->ReleaseStringChars(label, key);
    if (name.size() != 44 || name.compare(0, 12, L"renkan.test.") != 0) return ERROR_INVALID_NAME;
    HKEY prefs;
    auto error = RegOpenKeyExW(HKEY_CURRENT_USER, L"Software\\JavaSoft\\Prefs", 0, KEY_SET_VALUE, &prefs);
    if (error) return error;
    DWORD value = 1;
    error = RegSetValueExW(prefs, name.c_str(), 0, REG_DWORD, reinterpret_cast<BYTE*>(&value), sizeof(value));
    if (!error && RegDeleteValueW(prefs, name.c_str())) error = ERROR_WRITE_FAULT;
    RegCloseKey(prefs);
    return error;
}

extern "C" JNIEXPORT jint JNICALL Java_Probe_inherited(JNIEnv*, jclass, jlong handle) {
    DWORD flags;
    if (!GetHandleInformation(reinterpret_cast<HANDLE>(handle), &flags) || !(flags & HANDLE_FLAG_INHERIT))
        return ERROR_INVALID_HANDLE;
    return SetEvent(reinterpret_cast<HANDLE>(handle)) ? ERROR_SUCCESS : GetLastError();
}

extern "C" JNIEXPORT jint JNICALL Java_Probe_named(JNIEnv* env, jclass, jstring label, jboolean pipe) {
    auto key = env->GetStringChars(label, nullptr);
    if (!key) return ERROR_NOT_ENOUGH_MEMORY;
    std::wstring name(reinterpret_cast<const wchar_t*>(key), env->GetStringLength(label));
    env->ReleaseStringChars(label, key);
    HANDLE h = pipe ? CreateFileW(name.c_str(), GENERIC_READ, 0, nullptr, OPEN_EXISTING, 0, nullptr)
                    : OpenEventW(SYNCHRONIZE, FALSE, name.c_str());
    if (!h || h == INVALID_HANDLE_VALUE) return GetLastError();
    CloseHandle(h);
    return ERROR_SUCCESS;
}

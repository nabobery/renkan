#include <windows.h>
#include <jni.h>
#include <string>
#include <filesystem>
#include <winioctl.h>

extern "C" JNIEXPORT jint JNICALL Java_Probe_junction(JNIEnv*, jclass) {
    auto target = std::filesystem::absolute(L"..\\..\\..\\junction-canary").lexically_normal().wstring();
    auto substitute = L"\\??\\" + target;
    struct MountPoint {
        DWORD tag;
        WORD size, reserved;
        WORD offset, length, printOffset, printLength;
        wchar_t paths[2 * MAX_PATH + 8];
    } mount{};
    if (target.size() >= MAX_PATH) return ERROR_FILENAME_EXCED_RANGE;
    mount.tag = IO_REPARSE_TAG_MOUNT_POINT;
    mount.length = WORD(substitute.size() * sizeof(wchar_t));
    mount.printOffset = mount.length + sizeof(wchar_t);
    mount.printLength = WORD(target.size() * sizeof(wchar_t));
    mount.size = WORD(8 + mount.printOffset + mount.printLength + sizeof(wchar_t));
    wcscpy_s(mount.paths, substitute.c_str());
    wcscpy_s(mount.paths + substitute.size() + 1, MAX_PATH, target.c_str());
    if (!CreateDirectoryW(L"junction", nullptr)) return GetLastError();
    HANDLE h = CreateFileW(L"junction", GENERIC_WRITE, 0, nullptr, OPEN_EXISTING,
                           FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
    if (h == INVALID_HANDLE_VALUE) return GetLastError();
    DWORD bytes;
    DWORD error = DeviceIoControl(h, FSCTL_SET_REPARSE_POINT, &mount, 8 + mount.size,
                                  nullptr, 0, &bytes, nullptr) ? 0 : GetLastError();
    CloseHandle(h);
    return error;
}

extern "C" JNIEXPORT jint JNICALL Java_Probe_clipboard(JNIEnv*, jclass, jint format) {
    if (format < 0xc000 || format > 0xffff) return ERROR_INVALID_PARAMETER;
    if (!OpenClipboard(nullptr)) return GetLastError();
    SetLastError(ERROR_SUCCESS);
    // Never lock, copy or log the data behind the handle.
    HANDLE data = GetClipboardData(format);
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

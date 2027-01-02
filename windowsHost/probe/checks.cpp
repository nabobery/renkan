#include <windows.h>
#include <jni.h>
#include <string>
#include <filesystem>
#include <winioctl.h>
#include <cstring>
#include <initializer_list>
#include <utility>
#include "lower.h"

extern "C" JNIEXPORT void JNICALL Java_Probe_crash(JNIEnv*, jclass) {
    RaiseException(0xE0524B4E, EXCEPTION_NONCONTINUABLE, 0, nullptr);
}

extern "C" JNIEXPORT jint JNICALL Java_Probe_registry(JNIEnv* env, jclass, jstring suffix, jint index) {
    wchar_t text[256];
    DWORD bytes = sizeof(text);
    if (index == 2)
        return RegGetValueW(HKEY_LOCAL_MACHINE, L"SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion",
                            L"CurrentBuildNumber", RRF_RT_REG_SZ, nullptr, text, &bytes);
    if (index == 3)
        return RegGetValueW(HKEY_LOCAL_MACHINE, L"SYSTEM\\CurrentControlSet\\Control\\Nls\\CodePage",
                            L"ACP", RRF_RT_REG_SZ, nullptr, text, &bytes);
    if (env->GetStringLength(suffix) != 32) return ERROR_INVALID_NAME;
    std::wstring id(32, L'\0');
    env->GetStringRegion(suffix, 0, 32, reinterpret_cast<jchar*>(id.data()));
    if (id.find_first_not_of(L"0123456789abcdef") != std::wstring::npos) return ERROR_INVALID_NAME;
    auto path = L"Software\\Renkan-probe-" + id;
    if (index == 1) path += L"\\Profile";
    DWORD canary;
    bytes = sizeof(canary);
    auto status = RegGetValueW(HKEY_CURRENT_USER, path.c_str(), L"Canary", RRF_RT_REG_DWORD, nullptr, &canary, &bytes);
    if (status) return status;
    return canary == 42 ? ERROR_SUCCESS : ERROR_INVALID_DATA;
}

namespace {
constexpr unsigned surveyDepth = 4;
constexpr unsigned surveyKeys = 20000;
constexpr ULONGLONG surveyMillis = 20000;
constexpr size_t surveyListBytes = 900000;

struct Survey {
    HANDLE list;
    size_t listBytes = 0;
    bool listTruncated = false;
    unsigned attempted = 0, opened = 0, denied = 0, absent = 0, other = 0, enumErrors = 0, queryErrors = 0;
    unsigned writeErrors = 0;
    unsigned long long unwalked = 0;
    size_t laterHeaders = 0;
    ULONGLONG deadline;
    const char* stop = "none";

    void line(unsigned depth, const std::wstring& name) {
        std::string text = std::to_string(depth) + "\t";
        int size = WideCharToMultiByte(CP_UTF8, 0, name.c_str(), int(name.size()), nullptr, 0, nullptr, nullptr);
        std::string utf8(size_t(size > 0 ? size : 0), '\0');
        if (size > 0) WideCharToMultiByte(CP_UTF8, 0, name.c_str(), int(name.size()), utf8.data(), size, nullptr, nullptr);
        for (char& ch : utf8) if (static_cast<unsigned char>(ch) < 0x20) ch = '?';
        write(text + utf8 + "\n", laterHeaders);
    }

    void write(const std::string& text, size_t reserved) {
        if (listTruncated || writeErrors) return;
        if (listBytes + text.size() + reserved > surveyListBytes) {
            listTruncated = true;
            return;
        }
        DWORD written = 0;
        if (!WriteFile(list, text.data(), DWORD(text.size()), &written, nullptr) || written != text.size()) {
            ++writeErrors;
        }
        listBytes += written;
    }

    bool budget() {
        if (attempted >= surveyKeys) stop = "keys";
        else if (GetTickCount64() >= deadline) stop = "time";
        return std::strcmp(stop, "none") == 0;
    }

    void walk(HKEY key, unsigned depth) {
        if (depth == surveyDepth) {
            DWORD subkeys = 0;
            if (RegQueryInfoKeyW(key, nullptr, nullptr, nullptr, &subkeys, nullptr, nullptr, nullptr, nullptr,
                                 nullptr, nullptr, nullptr)) ++queryErrors;
            else unwalked += subkeys;
            return;
        }
        for (DWORD index = 0;; ++index) {
            if (!budget()) return;
            wchar_t name[256];
            DWORD length = 256;
            LSTATUS status = RegEnumKeyExW(key, index, name, &length, nullptr, nullptr, nullptr, nullptr);
            if (status == ERROR_NO_MORE_ITEMS) return;
            if (status) {
                ++enumErrors;
                return;
            }
            ++attempted;
            HKEY child;
            status = RegOpenKeyExW(key, name, 0, KEY_READ, &child);
            if (status == ERROR_ACCESS_DENIED) ++denied;
            else if (status == ERROR_FILE_NOT_FOUND) ++absent;
            else if (status) ++other;
            if (status) continue;
            ++opened;
            line(depth + 1, std::wstring(name, length));
            walk(child, depth + 1);
            RegCloseKey(child);
        }
    }
};

std::string target(HKEY root, const wchar_t* path) {
    HKEY key;
    LSTATUS status = RegOpenKeyExW(root, path, 0, KEY_READ, &key);
    if (!status) {
        RegCloseKey(key);
        return "open";
    }
    if (status == ERROR_ACCESS_DENIED) return "denied";
    if (status == ERROR_FILE_NOT_FOUND) return "absent";
    return "win" + std::to_string(status);
}

std::string targetGroup(HKEY root, std::initializer_list<const wchar_t*> paths) {
    unsigned present = 0, readable = 0, errors = 0;
    for (auto path : paths) {
        auto outcome = target(root, path);
        if (outcome == "open") ++readable;
        if (outcome == "open" || outcome == "denied") ++present;
        else if (outcome != "absent") ++errors;
    }
    return "present=" + std::to_string(present) + " readable=" + std::to_string(readable) +
           " errors=" + std::to_string(errors) + " of " + std::to_string(paths.size());
}
}

extern "C" JNIEXPORT jstring JNICALL Java_Probe_survey(JNIEnv* env, jclass) {
    HANDLE list = CreateFileW(L"survey", FILE_WRITE_DATA, 0, nullptr, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (list == INVALID_HANDLE_VALUE) {
        return env->NewStringUTF(("survey list=win" + std::to_string(GetLastError()) + "\n").c_str());
    }
    struct Root {
        const char* label;
        HKEY key;
        const wchar_t* path;
    };
    const Root roots[] = {{"HKLM\\SOFTWARE", HKEY_LOCAL_MACHINE, L"SOFTWARE"},
                          {"HKLM\\SYSTEM\\CurrentControlSet", HKEY_LOCAL_MACHINE, L"SYSTEM\\CurrentControlSet"},
                          {"HKCU", HKEY_CURRENT_USER, nullptr}};
    std::string report;
    size_t listBytes = 0;
    bool listTruncated = false;
    unsigned writeErrors = 0;
    size_t laterHeaders = 0;
    for (const auto& root : roots) laterHeaders += std::strlen(root.label) + 2;
    for (const auto& root : roots) {
        std::string header = std::string("#") + root.label + "\n";
        laterHeaders -= header.size();
        Survey survey{list};
        survey.listBytes = listBytes;
        survey.writeErrors = writeErrors;
        survey.laterHeaders = laterHeaders;
        survey.deadline = GetTickCount64() + surveyMillis;
        auto started = GetTickCount64();
        survey.write(header, 0);
        HKEY key;
        survey.attempted = 1;
        LSTATUS status = RegOpenKeyExW(root.key, root.path, 0, KEY_READ, &key);
        if (!status) {
            survey.opened = 1;
            survey.walk(key, 0);
            RegCloseKey(key);
        } else if (status == ERROR_ACCESS_DENIED) {
            survey.denied = 1;
        } else {
            survey.other = 1;
        }
        listBytes = survey.listBytes;
        listTruncated = listTruncated || survey.listTruncated;
        writeErrors = survey.writeErrors;
        report += std::string("survey ") + root.label + "=attempted=" + std::to_string(survey.attempted) +
                  " opened=" + std::to_string(survey.opened) + " denied=" + std::to_string(survey.denied) +
                  " absent=" + std::to_string(survey.absent) + " other=" + std::to_string(survey.other) +
                  " enumErrors=" + std::to_string(survey.enumErrors) +
                  " queryErrors=" + std::to_string(survey.queryErrors) +
                  " unwalked=" + std::to_string(survey.unwalked) +
                  " truncated=" + survey.stop + " ms=" + std::to_string(GetTickCount64() - started) + "\n";
    }
    CloseHandle(list);
    report += "survey list=bytes=" + std::to_string(listBytes) + " truncated=" + (listTruncated ? "1" : "0") +
              " writeErrors=" + std::to_string(writeErrors) + "\n";
    report += "survey limits=depth=" + std::to_string(surveyDepth) + " keys=" + std::to_string(surveyKeys) +
              " ms=" + std::to_string(surveyMillis) + " per subtree\n";
    const std::pair<const char*, std::string> targets[] = {
        {"HKCU Internet Settings", target(HKEY_CURRENT_USER, L"Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings")},
        {"HKCU Environment", target(HKEY_CURRENT_USER, L"Environment")},
        {"HKCU Volatile Environment", target(HKEY_CURRENT_USER, L"Volatile Environment")},
        {"HKCU Protected Storage", target(HKEY_CURRENT_USER, L"Software\\Microsoft\\Protected Storage System Provider")},
        {"HKCU Explorer history", targetGroup(HKEY_CURRENT_USER, {
            L"Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\RunMRU",
            L"Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\TypedPaths",
            L"Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\RecentDocs",
            L"Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\ComDlg32"})},
        {"HKCU browsers", targetGroup(HKEY_CURRENT_USER, {
            L"Software\\Google\\Chrome", L"Software\\Microsoft\\Edge", L"Software\\Mozilla",
            L"Software\\BraveSoftware", L"Software\\Opera Software", L"Software\\Vivaldi",
            L"Software\\Microsoft\\Internet Explorer\\IntelliForms"})},
        {"HKCU saved sessions", targetGroup(HKEY_CURRENT_USER, {
            L"Software\\SimonTatham\\PuTTY\\Sessions", L"Software\\Martin Prikryl\\WinSCP 2\\Sessions",
            L"Software\\OpenVPN-GUI", L"Software\\TightVNC", L"Software\\ORL\\WinVNC3",
            L"Software\\Microsoft\\Terminal Server Client\\Servers"})},
        {"HKCU identity", targetGroup(HKEY_CURRENT_USER, {
            L"Software\\Microsoft\\IdentityCRL", L"Software\\Microsoft\\Office\\16.0\\Common\\Identity",
            L"Software\\Microsoft\\OneDrive\\Accounts", L"Software\\Microsoft\\Windows\\CurrentVersion\\AAD"})},
        {"HKLM Winlogon", target(HKEY_LOCAL_MACHINE, L"SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion\\Winlogon")},
        {"HKLM SAM", target(HKEY_LOCAL_MACHINE, L"SAM\\SAM")},
        {"HKLM SECURITY", target(HKEY_LOCAL_MACHINE, L"SECURITY\\Policy")},
        {"HKLM LSA", target(HKEY_LOCAL_MACHINE, L"SYSTEM\\CurrentControlSet\\Control\\Lsa")},
        {"HKLM Environment", target(HKEY_LOCAL_MACHINE,
            L"SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Environment")},
    };
    for (const auto& [name, outcome] : targets) report += std::string("target ") + name + "=" + outcome + "\n";
    return env->NewStringUTF(report.c_str());
}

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
    if (!lower::guardedHandleInformation(reinterpret_cast<HANDLE>(handle), flags) || !(flags & HANDLE_FLAG_INHERIT))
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

extern "C" JNIEXPORT jstring JNICALL Java_Probe_lowered(JNIEnv* env, jclass, jstring suffix, jstring label) {
    if (env->GetStringLength(suffix) != 32) return env->NewStringUTF("lowered id=invalid\n");
    std::wstring id(32, L'\0');
    env->GetStringRegion(suffix, 0, 32, reinterpret_cast<jchar*>(id.data()));
    if (id.find_first_not_of(L"0123456789abcdef") != std::wstring::npos) return env->NewStringUTF("lowered id=invalid\n");
    auto chars = env->GetStringUTFChars(label, nullptr);
    if (!chars) return nullptr;
    std::string prefix = std::string("lowered ") + chars;
    env->ReleaseStringUTFChars(label, chars);
    return env->NewStringUTF(lower::evidence(prefix, id).c_str());
}

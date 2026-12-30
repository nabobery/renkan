#pragma once
#include <windows.h>
#include <winternl.h>
#include <tlhelp32.h>
#include <sddl.h>
#include <map>
#include <string>
#include <vector>

// Lowers a helper that starts with an impersonation token carrying registryRead to its primary token, which
// carries none, and reports evidence that the registry access is gone. Only synthetic canary values are read.
namespace lower {

constexpr ULONG processHandleInformation = 51;
constexpr NTSTATUS lengthMismatch = NTSTATUS(0xC0000004);

constexpr DWORD invalidHandle = 0xC0000008;

// Strict handle checks raise an exception when a handle is used after another thread closed it. These wrappers
// turn that exception into an error for a handle taken from a snapshot of the handle table.
inline int vanished(DWORD code) {
    return code == invalidHandle ? EXCEPTION_EXECUTE_HANDLER : EXCEPTION_CONTINUE_SEARCH;
}

inline NTSTATUS guardedType(HANDLE handle, void* info, ULONG size) {
    __try {
        ULONG length = 0;
        return NtQueryObject(handle, ObjectTypeInformation, info, size, &length);
    } __except (vanished(GetExceptionCode())) {
        return NTSTATUS(invalidHandle);
    }
}

inline LSTATUS guardedCanary(HKEY key, DWORD& value) {
    __try {
        DWORD bytes = sizeof(value);
        return RegGetValueW(key, nullptr, L"Canary", RRF_RT_REG_DWORD, nullptr, &value, &bytes);
    } __except (vanished(GetExceptionCode())) {
        return ERROR_INVALID_HANDLE;
    }
}

inline BOOL guardedClose(HANDLE handle) {
    __try {
        return CloseHandle(handle);
    } __except (vanished(GetExceptionCode())) {
        return FALSE;
    }
}

struct HandleEntry {
    HANDLE value;
    ULONG_PTR handles, pointers;
    ACCESS_MASK access;
    ULONG type, attributes, reserved;
};

struct HandleSnapshot {
    ULONG_PTR count, reserved;
    HandleEntry entries[1];
};

// Lists this process's handles whose object type has the given name, or returns false if Windows refuses.
inline bool handles(const wchar_t* type, std::vector<HANDLE>& found) {
    found.clear();
    std::vector<BYTE> buffer(64 * 1024);
    NTSTATUS status;
    for (;;) {
        ULONG needed = 0;
        status = NtQueryInformationProcess(GetCurrentProcess(), PROCESSINFOCLASS(processHandleInformation),
                                           buffer.data(), ULONG(buffer.size()), &needed);
        if (status != lengthMismatch) break;
        if (needed > 4 * 1024 * 1024) return false;
        buffer.resize(needed + 4096);
    }
    if (status < 0) return false;
    auto snapshot = reinterpret_cast<HandleSnapshot*>(buffer.data());
    std::map<ULONG, bool> matches;
    for (ULONG_PTR i = 0; i < snapshot->count; ++i) {
        const auto& entry = snapshot->entries[i];
        auto known = matches.find(entry.type);
        if (known == matches.end()) {
            alignas(8) BYTE info[1024];
            bool match = false;
            if (guardedType(entry.value, info, sizeof(info)) >= 0) {
                const auto& name = reinterpret_cast<PUBLIC_OBJECT_TYPE_INFORMATION*>(info)->TypeName;
                match = name.Length == wcslen(type) * sizeof(wchar_t) &&
                        wmemcmp(name.Buffer, type, name.Length / sizeof(wchar_t)) == 0;
            } else {
                continue;
            }
            known = matches.emplace(entry.type, match).first;
        }
        if (known->second) found.push_back(entry.value);
    }
    return true;
}

inline std::string win(LSTATUS status) {
    return status ? "win" + std::to_string(status) : "open";
}

inline std::wstring userSid() {
    alignas(8) BYTE buffer[512];
    DWORD size;
    if (!GetTokenInformation(GetCurrentProcessToken(), TokenUser, buffer, sizeof(buffer), &size)) return L"";
    LPWSTR text;
    if (!ConvertSidToStringSidW(reinterpret_cast<TOKEN_USER*>(buffer)->User.Sid, &text)) return L"";
    std::wstring sid = text;
    LocalFree(text);
    return sid;
}

// Opens a key by its full registry path, so the result depends on that key's access list alone.
inline LSTATUS openKey(const std::wstring& path, ACCESS_MASK access, HANDLE& key) {
    UNICODE_STRING name{USHORT(path.size() * sizeof(wchar_t)), USHORT(path.size() * sizeof(wchar_t)),
                        const_cast<wchar_t*>(path.c_str())};
    OBJECT_ATTRIBUTES object;
    InitializeObjectAttributes(&object, &name, OBJ_CASE_INSENSITIVE, nullptr, nullptr);
    using Open = NTSTATUS(NTAPI*)(PHANDLE, ACCESS_MASK, POBJECT_ATTRIBUTES);
    static auto open = reinterpret_cast<Open>(GetProcAddress(GetModuleHandleW(L"ntdll.dll"), "NtOpenKey"));
    key = nullptr;
    if (!open) return ERROR_PROC_NOT_FOUND;
    NTSTATUS status = open(&key, access, &object);
    return status < 0 ? LSTATUS(RtlNtStatusToDosError(status)) : ERROR_SUCCESS;
}

inline LSTATUS readCanary(HKEY key) {
    DWORD value = 0;
    auto status = guardedCanary(key, value);
    if (status) return status;
    return value == 42 ? ERROR_SUCCESS : ERROR_INVALID_DATA;
}

// Opens a synthetic canary and reads its value.
inline LSTATUS canary(const std::wstring& path) {
    HANDLE key;
    auto status = openKey(path, KEY_QUERY_VALUE, key);
    if (status) return status;
    status = readCanary(static_cast<HKEY>(key));
    CloseHandle(key);
    return status;
}

// Opens a key the helper must not read, without reading any of its values.
inline LSTATUS probeKey(const std::wstring& path) {
    HANDLE key;
    auto status = openKey(path, KEY_QUERY_VALUE, key);
    if (!status) CloseHandle(key);
    return status;
}

struct Paths {
    std::wstring readable, child, user;
};

inline Paths paths(const std::wstring& id) {
    std::wstring user = L"\\REGISTRY\\USER\\" + userSid();
    std::wstring readable = user + L"\\Software\\Renkan-probe-" + id + L"\\Readable";
    return {readable, readable + L"\\Child", user};
}

inline const std::pair<const char*, const wchar_t*> machineKeys[] = {
    {"HKLM SideBySide", L"\\REGISTRY\\MACHINE\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\SideBySide"},
    {"HKLM CurrentVersion", L"\\REGISTRY\\MACHINE\\SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion"},
    {"HKLM Winlogon", L"\\REGISTRY\\MACHINE\\SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion\\Winlogon"},
    {"HKLM Environment", L"\\REGISTRY\\MACHINE\\SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Environment"},
};

inline const std::pair<const char*, const wchar_t*> userKeys[] = {
    {"HKCU Environment", L"\\Environment"},
    {"HKCU Desktop", L"\\Control Panel\\Desktop"},
    {"HKCU Classes", L"\\Software\\Classes"},
};

// Describes the calling thread's own token through the pseudo-handle, which needs no access to the token object.
inline std::string thread() {
    SECURITY_IMPERSONATION_LEVEL level{};
    DWORD size;
    if (!GetTokenInformation(GetCurrentThreadToken(), TokenImpersonationLevel, &level, sizeof(level), &size)) {
        DWORD error = GetLastError();
        return error == ERROR_NO_TOKEN ? "primary" : "win" + std::to_string(error);
    }
    std::string text = "impersonating level=" + std::to_string(level);
    alignas(8) BYTE buffer[4096];
    if (GetTokenInformation(GetCurrentThreadToken(), TokenCapabilities, buffer, sizeof(buffer), &size)) {
        text += " capabilities=" + std::to_string(reinterpret_cast<TOKEN_GROUPS*>(buffer)->GroupCount);
    }
    return text;
}

inline unsigned effectiveCapabilities() {
    alignas(8) BYTE buffer[4096];
    DWORD size;
    if (!GetTokenInformation(GetCurrentThreadEffectiveToken(), TokenCapabilities, buffer, sizeof(buffer), &size)) {
        return ~0u;
    }
    return reinterpret_cast<TOKEN_GROUPS*>(buffer)->GroupCount;
}

// Counts this process's threads that still impersonate. A thread whose token cannot be checked counts as an error.
inline std::string threads() {
    auto snapshot = CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0);
    if (snapshot == INVALID_HANDLE_VALUE) return "win" + std::to_string(GetLastError());
    THREADENTRY32 entry{sizeof(entry)};
    unsigned count = 0, impersonating = 0, errors = 0;
    for (BOOL more = Thread32First(snapshot, &entry); more; more = Thread32Next(snapshot, &entry)) {
        if (entry.th32OwnerProcessID != GetCurrentProcessId()) continue;
        ++count;
        HANDLE thread = OpenThread(THREAD_QUERY_LIMITED_INFORMATION, FALSE, entry.th32ThreadID);
        if (!thread) {
            ++errors;
            continue;
        }
        HANDLE token;
        // Windows reports a missing token before checking access, so a denial still shows a token is present.
        if (OpenThreadToken(thread, TOKEN_QUERY, TRUE, &token)) {
            ++impersonating;
            CloseHandle(token);
        } else if (GetLastError() == ERROR_ACCESS_DENIED) {
            ++impersonating;
        } else if (GetLastError() != ERROR_NO_TOKEN) {
            ++errors;
        }
        CloseHandle(thread);
    }
    CloseHandle(snapshot);
    return std::to_string(count) + " impersonating=" + std::to_string(impersonating) +
           " errors=" + std::to_string(errors);
}

// Reports whether a handle value still names a registry key in this process's handle table. Using a closed
// handle directly would raise an exception under strict handle checks, so the table is consulted instead.
inline std::string held(HANDLE value) {
    std::vector<HANDLE> keys;
    if (!handles(L"Key", keys)) return "unavailable";
    for (auto key : keys) {
        if (key == value) return "open";
    }
    return "closed";
}

// Tries to read the synthetic canary value through every registry handle this process holds.
inline std::string heldKeys() {
    std::vector<HANDLE> keys;
    if (!handles(L"Key", keys)) return "unavailable";
    unsigned readable = 0;
    for (auto key : keys) {
        if (!readCanary(static_cast<HKEY>(key))) ++readable;
    }
    return std::to_string(keys.size()) + " readable=" + std::to_string(readable);
}

inline std::string tokenHandles() {
    std::vector<HANDLE> tokens;
    if (!handles(L"Token", tokens)) return "unavailable";
    unsigned capable = 0;
    for (auto token : tokens) {
        alignas(8) BYTE buffer[4096];
        DWORD size;
        if (!GetTokenInformation(token, TokenCapabilities, buffer, sizeof(buffer), &size) ||
            reinterpret_cast<TOKEN_GROUPS*>(buffer)->GroupCount) ++capable;
    }
    return std::to_string(tokens.size()) + " capable=" + std::to_string(capable);
}

// Reports what this thread can reach. Lines start with the prefix and hold name=outcome pairs.
inline std::string evidence(const std::string& prefix, const std::wstring& id) {
    auto where = paths(id);
    std::string report;
    auto add = [&](const std::string& name, const std::string& value) {
        report += prefix + " " + name + "=" + value + "\n";
    };
    add("thread", thread());
    add("effective capabilities", std::to_string(effectiveCapabilities()));
    add("canary", win(canary(where.readable)));
    add("child canary", win(canary(where.child)));
    for (const auto& [name, path] : machineKeys) add(name, win(probeKey(path)));
    for (const auto& [name, path] : userKeys) add(name, win(probeKey(where.user + path)));
    add("key handles", heldKeys());
    add("token handles", tokenHandles());
    add("threads", threads());
    return report;
}

// Flushes the registry's cached root handles, then closes every remaining registry handle in this process.
// Sets complete only when Windows listed the handles every time and none remain.
inline std::string closeKeys(bool& complete) {
    complete = false;
    std::vector<HANDLE> keys;
    if (!handles(L"Key", keys)) return "registry handles=unavailable\n";
    long long found = keys.size();
    for (auto root : {HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE, HKEY_CLASSES_ROOT, HKEY_USERS, HKEY_CURRENT_CONFIG}) {
        RegCloseKey(root);
    }
    if (!handles(L"Key", keys)) return "registry handles=unavailable\n";
    long long cached = found - static_cast<long long>(keys.size());
    unsigned closed = 0, failed = 0;
    for (auto key : keys) {
        if (guardedClose(key)) ++closed;
        else ++failed;
    }
    if (!handles(L"Key", keys)) return "registry handles=unavailable\n";
    complete = !failed && keys.empty();
    return "registry handles=found=" + std::to_string(found) + " cached=" + std::to_string(cached) +
           " closed=" + std::to_string(closed) + " failed=" + std::to_string(failed) +
           " remaining=" + std::to_string(keys.size()) + "\n";
}
}

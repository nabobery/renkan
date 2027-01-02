#pragma once
#include <windows.h>
#include <winternl.h>
#include <tlhelp32.h>
#include <sddl.h>
#include <algorithm>
#include <cstddef>
#include <cstring>
#include <cwctype>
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

inline BOOL guardedTokenInfo(HANDLE token, TOKEN_INFORMATION_CLASS kind, void* buffer, DWORD size) {
    __try {
        DWORD length;
        return GetTokenInformation(token, kind, buffer, size, &length);
    } __except (vanished(GetExceptionCode())) {
        return FALSE;
    }
}

// Reads a handle's flags. An unused handle value then fails with ERROR_INVALID_HANDLE instead of raising.
inline BOOL guardedHandleInformation(HANDLE handle, DWORD& flags) {
    __try {
        return GetHandleInformation(handle, &flags);
    } __except (vanished(GetExceptionCode())) {
        SetLastError(ERROR_INVALID_HANDLE);
        return FALSE;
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

constexpr size_t maxHandleBuffer = 4 * 1024 * 1024;

// Returns the next buffer size for a handle snapshot Windows said needs `needed` bytes, or 0 past the limit.
inline size_t grownSize(size_t current, ULONG needed) {
    size_t fit = size_t(needed) + 4096;
    if (fit > maxHandleBuffer || current >= maxHandleBuffer) return 0;
    return (std::min)((std::max)(fit, current * 2), maxHandleBuffer);
}

// Reports whether an ObjectTypeInformation result names the given object type.
inline bool typeNamed(const BYTE* info, const wchar_t* type) {
    const auto& name = reinterpret_cast<const PUBLIC_OBJECT_TYPE_INFORMATION*>(info)->TypeName;
    return name.Length == wcslen(type) * sizeof(wchar_t) &&
           wmemcmp(name.Buffer, type, name.Length / sizeof(wchar_t)) == 0;
}

// One entry of an ObjectTypesInformation table, as Windows lays it out. The type's name follows the entry.
struct ObjectTypeEntry {
    UNICODE_STRING name;
    ULONG totals[12];
    ULONG invalidAttributes;
    GENERIC_MAPPING mapping;
    ULONG validAccess;
    BOOLEAN securityRequired, maintainHandleCount;
    UCHAR index;
    CHAR reservedByte;
    ULONG poolType, pagedCharge, nonPagedCharge;
};
#ifdef _WIN64
static_assert(sizeof(ObjectTypeEntry) == 0x68 && offsetof(ObjectTypeEntry, index) == 0x5A,
              "ObjectTypeEntry must match Windows' OBJECT_TYPE_INFORMATION");
#endif

constexpr ULONG objectTypesInformation = 3;

// Finds the index Windows gives objects of the named type in an ObjectTypesInformation table of `size` bytes.
// Returns false, so the caller lists nothing, when an entry or name runs past the buffer, a name's lengths or
// address differ from the layout Windows writes, an index is below 2 or repeats, or the type is missing or
// listed twice.
inline bool typeIndex(const BYTE* data, size_t size, const wchar_t* type, ULONG& index) {
    auto aligned = [](size_t offset) { return (offset + sizeof(ULONG_PTR) - 1) & ~(sizeof(ULONG_PTR) - 1); };
    if (size < sizeof(ULONG)) return false;
    ULONG count;
    memcpy(&count, data, sizeof(count));
    size_t wanted = wcslen(type) * sizeof(wchar_t), offset = aligned(sizeof(ULONG));
    bool seen[256]{}, found = false;
    for (ULONG i = 0; i < count; ++i) {
        if (offset > size || size - offset < sizeof(ObjectTypeEntry)) return false;
        ObjectTypeEntry entry;
        memcpy(&entry, data + offset, sizeof(entry));
        size_t name = offset + sizeof(ObjectTypeEntry), bytes = entry.name.MaximumLength;
        if (entry.name.Length > bytes || entry.name.Length % sizeof(wchar_t) || size - name < bytes) return false;
        if (entry.name.Length && reinterpret_cast<const BYTE*>(entry.name.Buffer) != data + name) return false;
        if (entry.index < 2 || seen[entry.index]) return false;
        seen[entry.index] = true;
        if (entry.name.Length == wanted && memcmp(data + name, type, wanted) == 0) {
            if (found) return false;
            found = true;
            index = entry.index;
        }
        offset = aligned(name + bytes);
    }
    return found;
}

// Picks the handles whose snapshot entry carries the given type index from a ProcessHandleInformation snapshot of
// `size` bytes. The index comes from the snapshot itself, so a value another thread closes or Windows reuses
// during the scan neither hides an entry nor adds one. Returns false if the snapshot does not fit its buffer.
inline bool matchHandles(const BYTE* data, size_t size, ULONG index, std::vector<HANDLE>& found) {
    found.clear();
    constexpr size_t header = offsetof(HandleSnapshot, entries);
    if (size < header) return false;
    auto snapshot = reinterpret_cast<const HandleSnapshot*>(data);
    if (snapshot->count > (size - header) / sizeof(HandleEntry)) return false;
    for (ULONG_PTR i = 0; i < snapshot->count; ++i) {
        if (snapshot->entries[i].type == index) found.push_back(snapshot->entries[i].value);
    }
    return true;
}

struct Closing {
    unsigned closed = 0, skipped = 0, failed = 0;
};

// Closes each listed handle that still names an object of the given type when its turn comes. Another thread
// may close a listed handle after the listing and Windows may give its value to a new object, so a value that
// no longer names that type, or no longer names anything, is skipped rather than closed. A type query that
// fails for any other reason, and a close that fails, count as failed and leave the handle open.
template <class TypeOf, class Close>
Closing closeIfStill(const std::vector<HANDLE>& listed, const wchar_t* type, TypeOf typeOf, Close close) {
    Closing result;
    for (auto handle : listed) {
        alignas(8) BYTE info[1024];
        NTSTATUS status = typeOf(handle, info, ULONG(sizeof(info)));
        if (status == NTSTATUS(invalidHandle) || (status >= 0 && !typeNamed(info, type))) ++result.skipped;
        else if (status < 0 || !close(handle)) ++result.failed;
        else ++result.closed;
    }
    return result;
}

// Fills buffer with what query writes, growing it while Windows reports that it needs more room, and sets
// returned to the bytes Windows reports it wrote. Returns false if Windows refuses, the result would pass the
// buffer limit, or a success reports no bytes or more bytes than the buffer holds.
template <class Query>
bool queryGrowing(std::vector<BYTE>& buffer, Query query, size_t& returned) {
    returned = 0;
    for (int attempt = 0; attempt < 8; ++attempt) {
        ULONG needed = 0;
        NTSTATUS status = query(buffer.data(), ULONG(buffer.size()), &needed);
        if (status >= 0) {
            if (!needed || needed > buffer.size()) return false;
            returned = needed;
            return true;
        }
        if (status != lengthMismatch) return false;
        auto next = grownSize(buffer.size(), needed);
        if (!next) return false;
        buffer.resize(next);
    }
    return false;
}

// Lists the handles of the named type from an ObjectTypesInformation query and a ProcessHandleInformation
// query, each called like NtQueryObject or NtQueryInformationProcess with a buffer, its size and the returned
// length. Both tables are read only up to the length Windows returned.
template <class TypesQuery, class SnapshotQuery>
bool listHandles(const wchar_t* type, TypesQuery queryTypes, SnapshotQuery querySnapshot,
                 std::vector<HANDLE>& found) {
    found.clear();
    std::vector<BYTE> types(64 * 1024), snapshot(64 * 1024);
    size_t typesSize = 0, snapshotSize = 0;
    ULONG index = 0;
    return queryGrowing(types, queryTypes, typesSize) && typeIndex(types.data(), typesSize, type, index) &&
           queryGrowing(snapshot, querySnapshot, snapshotSize) &&
           matchHandles(snapshot.data(), snapshotSize, index, found);
}

// Lists this process's handles whose object type has the given name, or returns false if Windows refuses.
inline bool handles(const wchar_t* type, std::vector<HANDLE>& found) {
    return listHandles(
        type,
        [](void* data, ULONG size, ULONG* needed) {
            return NtQueryObject(nullptr, OBJECT_INFORMATION_CLASS(objectTypesInformation), data, size, needed);
        },
        [](void* data, ULONG size, ULONG* needed) {
            return NtQueryInformationProcess(GetCurrentProcess(), PROCESSINFOCLASS(processHandleInformation), data,
                                             size, needed);
        },
        found);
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

struct ThreadScan {
    DWORD error = 0;
    unsigned count = 0, impersonating = 0, errors = 0;
};

// Counts this process's threads that still impersonate. A thread whose token cannot be checked counts as an error.
// error is set when Windows gave no thread snapshot.
inline ThreadScan threadScan() {
    ThreadScan scan;
    auto snapshot = CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0);
    if (snapshot == INVALID_HANDLE_VALUE) {
        scan.error = GetLastError();
        return scan;
    }
    THREADENTRY32 entry{sizeof(entry)};
    for (BOOL more = Thread32First(snapshot, &entry); more; more = Thread32Next(snapshot, &entry)) {
        if (entry.th32OwnerProcessID != GetCurrentProcessId()) continue;
        ++scan.count;
        HANDLE thread = OpenThread(THREAD_QUERY_LIMITED_INFORMATION, FALSE, entry.th32ThreadID);
        if (!thread) {
            ++scan.errors;
            continue;
        }
        HANDLE token;
        // Windows reports a missing token before checking access, so a denial still shows a token is present.
        if (OpenThreadToken(thread, TOKEN_QUERY, TRUE, &token)) {
            ++scan.impersonating;
            CloseHandle(token);
        } else if (GetLastError() == ERROR_ACCESS_DENIED) {
            ++scan.impersonating;
        } else if (GetLastError() != ERROR_NO_TOKEN) {
            ++scan.errors;
        }
        CloseHandle(thread);
    }
    DWORD end = GetLastError();
    if (end != ERROR_NO_MORE_FILES) scan.error = end ? end : ERROR_GEN_FAILURE;
    CloseHandle(snapshot);
    return scan;
}

inline std::string threads() {
    auto scan = threadScan();
    if (scan.error) return "win" + std::to_string(scan.error);
    return std::to_string(scan.count) + " impersonating=" + std::to_string(scan.impersonating) +
           " errors=" + std::to_string(scan.errors);
}

constexpr ULONG threadStartAddress = 9;

// Names the module a thread of this process started in, in lower case.
inline std::string startModule(DWORD id) {
    HANDLE thread = OpenThread(THREAD_QUERY_INFORMATION, FALSE, id);
    if (!thread) thread = OpenThread(THREAD_QUERY_LIMITED_INFORMATION, FALSE, id);
    if (!thread) return "unopened";
    void* start = nullptr;
    NTSTATUS status = NtQueryInformationThread(thread, THREADINFOCLASS(threadStartAddress), &start,
                                               ULONG(sizeof(start)), nullptr);
    CloseHandle(thread);
    if (status < 0) return "unreadable";
    HMODULE module;
    if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                            static_cast<LPCWSTR>(start), &module)) {
        return "unmapped";
    }
    wchar_t path[MAX_PATH];
    DWORD length = GetModuleFileNameW(module, path, MAX_PATH);
    if (!length || length >= MAX_PATH) return "unnamed";
    std::wstring file(path, length);
    std::string name;
    for (auto c : file.substr(file.find_last_of(L'\\') + 1)) name += c < 128 ? char(towlower(c)) : '?';
    return name;
}

// Counts this process's threads other than the calling one, then the module each started in as name=count pairs.
inline std::string otherThreads() {
    auto snapshot = CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0);
    if (snapshot == INVALID_HANDLE_VALUE) return "win" + std::to_string(GetLastError());
    std::map<std::string, unsigned> starts;
    unsigned count = 0;
    THREADENTRY32 entry{sizeof(entry)};
    BOOL more = Thread32First(snapshot, &entry);
    for (; more; more = Thread32Next(snapshot, &entry)) {
        if (entry.th32OwnerProcessID != GetCurrentProcessId() || entry.th32ThreadID == GetCurrentThreadId()) continue;
        ++count;
        ++starts[startModule(entry.th32ThreadID)];
    }
    DWORD end = GetLastError();
    CloseHandle(snapshot);
    if (end != ERROR_NO_MORE_FILES) return "win" + std::to_string(end ? end : ERROR_GEN_FAILURE);
    std::string text = std::to_string(count);
    for (const auto& [module, number] : starts) text += " " + module + "=" + std::to_string(number);
    return text;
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

// The handles of one type in this process. listed is false when Windows refused to list them. matched counts
// the handles that pass the scan's own test: a readable canary for keys, a capability for tokens.
struct HandleScan {
    bool listed = false;
    size_t count = 0;
    unsigned matched = 0;
};

// Tries to read the synthetic canary value through every registry handle this process holds.
inline HandleScan keyScan() {
    HandleScan scan;
    std::vector<HANDLE> keys;
    if (!handles(L"Key", keys)) return scan;
    scan.listed = true;
    scan.count = keys.size();
    for (auto key : keys) {
        if (!readCanary(static_cast<HKEY>(key))) ++scan.matched;
    }
    return scan;
}

// Counts token handles that carry any capability. A token whose capabilities cannot be read counts as carrying one.
inline HandleScan tokenScan() {
    HandleScan scan;
    std::vector<HANDLE> tokens;
    if (!handles(L"Token", tokens)) return scan;
    scan.listed = true;
    scan.count = tokens.size();
    for (auto token : tokens) {
        alignas(8) BYTE buffer[4096];
        if (!guardedTokenInfo(token, TokenCapabilities, buffer, sizeof(buffer)) ||
            reinterpret_cast<TOKEN_GROUPS*>(buffer)->GroupCount) ++scan.matched;
    }
    return scan;
}

inline std::string heldKeys() {
    auto scan = keyScan();
    if (!scan.listed) return "unavailable";
    return std::to_string(scan.count) + " readable=" + std::to_string(scan.matched);
}

inline std::string tokenHandles() {
    auto scan = tokenScan();
    if (!scan.listed) return "unavailable";
    return std::to_string(scan.count) + " capable=" + std::to_string(scan.matched);
}

// What remains reachable on the calling thread and in the process after lowering.
struct Remaining {
    bool primary = false;
    unsigned capabilities = ~0u;
    HandleScan keys, tokens;
    ThreadScan threads;
};

inline Remaining remaining() {
    return {thread() == "primary", effectiveCapabilities(), keyScan(), tokenScan(), threadScan()};
}

// The results the helper must have before it may create the VM. winsock is WSAStartup's result, or -1.
struct Gate {
    bool reverted = false, closed = false, jvmRequired = false, jvmLoaded = false;
    int winsock = -1;
    Remaining after;
};

// Names every reason the gate refuses, comma separated, or returns an empty string when it permits.
inline std::string refusals(const Gate& gate) {
    std::string reasons;
    auto refuse = [&](bool failed, const char* reason) {
        if (failed) reasons += (reasons.empty() ? "" : ",") + std::string(reason);
    };
    refuse(!gate.reverted, "revert");
    refuse(!gate.closed, "close");
    refuse(!gate.after.primary || gate.after.capabilities != 0, "token");
    const auto& after = gate.after;
    refuse(!after.keys.listed || after.keys.count, "key handles");
    refuse(!after.tokens.listed || after.tokens.matched, "token handles");
    refuse(after.threads.error || after.threads.errors || after.threads.impersonating || !after.threads.count,
           "threads");
    refuse(gate.jvmRequired && !gate.jvmLoaded, "jvm");
    refuse(gate.jvmRequired && gate.winsock != 0, "winsock");
    return reasons;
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

// Flushes the registry's cached root handles, then closes every remaining registry handle in this process. A
// listed value that no longer names a key when its turn comes is skipped, not closed. Sets complete only when
// Windows listed the handles every time, no close failed and none remain.
inline std::string closeKeys(bool& complete) {
    complete = false;
    std::vector<HANDLE> keys;
    if (!handles(L"Key", keys)) return "registry handles=unavailable\n";
    long long found = keys.size();
    for (auto root : {HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE, HKEY_CLASSES_ROOT, HKEY_USERS, HKEY_CURRENT_CONFIG,
                      HKEY_CURRENT_USER_LOCAL_SETTINGS}) {
        RegCloseKey(root);
    }
    if (!handles(L"Key", keys)) return "registry handles=unavailable\n";
    long long cached = found - static_cast<long long>(keys.size());
    auto closing = closeIfStill(keys, L"Key", guardedType, guardedClose);
    if (!handles(L"Key", keys)) return "registry handles=unavailable\n";
    complete = !closing.failed && keys.empty();
    return "registry handles=found=" + std::to_string(found) + " cached=" + std::to_string(cached) +
           " closed=" + std::to_string(closing.closed) + " skipped=" + std::to_string(closing.skipped) +
           " failed=" + std::to_string(closing.failed) + " remaining=" + std::to_string(keys.size()) + "\n";
}
}

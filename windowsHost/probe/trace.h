#pragma once
#include <windows.h>
#include <winternl.h>
#include <sddl.h>
#include <atomic>
#include <cstring>
#include <string>

// Records the registry calls this process makes while the JVM DLL loads. It patches this process's own ntdll
// stubs and calls the system service directly, so it needs no tools and changes nothing outside the process.
// It records key paths, value names and status codes. It never records value data.
namespace trace {

constexpr ULONG keyNameInformation = 3;
using OpenKey = NTSTATUS(NTAPI*)(PHANDLE, ACCESS_MASK, POBJECT_ATTRIBUTES);
using OpenKeyEx = NTSTATUS(NTAPI*)(PHANDLE, ACCESS_MASK, POBJECT_ATTRIBUTES, ULONG);
using CreateKey = NTSTATUS(NTAPI*)(PHANDLE, ACCESS_MASK, POBJECT_ATTRIBUTES, ULONG, PUNICODE_STRING, ULONG, PULONG);
using QueryValueKey = NTSTATUS(NTAPI*)(HANDLE, PUNICODE_STRING, ULONG, PVOID, ULONG, PULONG);
using QueryKey = NTSTATUS(NTAPI*)(HANDLE, ULONG, PVOID, ULONG, PULONG);

inline OpenKey openKey;
inline OpenKeyEx openKeyEx;
inline CreateKey createKey;
inline QueryValueKey queryValueKey;
inline QueryKey queryKey;
inline SRWLOCK lock = SRWLOCK_INIT;
inline std::wstring* entries;
inline std::wstring* user;
inline std::wstring* container;
inline std::wstring* deny;
inline std::atomic<unsigned> denied{0};

inline std::wstring keyName(HANDLE key) {
    alignas(8) BYTE buffer[2048];
    ULONG size = 0;
    if (!key || queryKey(key, keyNameInformation, buffer, sizeof(buffer) - sizeof(wchar_t), &size) < 0) return L"?";
    auto length = *reinterpret_cast<ULONG*>(buffer);
    return std::wstring(reinterpret_cast<wchar_t*>(buffer + sizeof(ULONG)), length / sizeof(wchar_t));
}

inline std::wstring path(POBJECT_ATTRIBUTES object) {
    std::wstring name;
    if (object->RootDirectory) name = keyName(object->RootDirectory) + L"\\";
    if (object->ObjectName) name.append(object->ObjectName->Buffer, object->ObjectName->Length / sizeof(wchar_t));
    for (auto* secret : {user, container}) {
        if (!secret || secret->empty()) continue;
        for (size_t at; (at = name.find(*secret)) != std::wstring::npos;) {
            name.replace(at, secret->size(), secret == user ? L"<user>" : L"<container>");
        }
    }
    return name;
}

inline void record(const wchar_t* call, const std::wstring& name, ACCESS_MASK access, NTSTATUS status) {
    wchar_t prefix[64];
    swprintf_s(prefix, L"%s %08lx 0x%lx ", call, static_cast<unsigned long>(status), access);
    auto line = prefix + name + L"\n";
    AcquireSRWLockExclusive(&lock);
    if (entries->find(line) == std::wstring::npos) entries->append(line);
    ReleaseSRWLockExclusive(&lock);
}

inline bool forced(const std::wstring& name) {
    return deny && !deny->empty() && _wcsicmp(name.c_str(), deny->c_str()) == 0 && ++denied;
}

inline NTSTATUS NTAPI hookOpenKey(PHANDLE key, ACCESS_MASK access, POBJECT_ATTRIBUTES object) {
    auto name = path(object);
    NTSTATUS status = forced(name) ? NTSTATUS(0xC0000022) : openKey(key, access, object);
    record(L"open", name, access, status);
    return status;
}

inline NTSTATUS NTAPI hookOpenKeyEx(PHANDLE key, ACCESS_MASK access, POBJECT_ATTRIBUTES object, ULONG options) {
    auto name = path(object);
    NTSTATUS status = forced(name) ? NTSTATUS(0xC0000022) : openKeyEx(key, access, object, options);
    record(L"openEx", name, access, status);
    return status;
}

inline NTSTATUS NTAPI hookCreateKey(PHANDLE key, ACCESS_MASK access, POBJECT_ATTRIBUTES object, ULONG index,
                                    PUNICODE_STRING kind, ULONG options, PULONG disposition) {
    auto name = path(object);
    NTSTATUS status = forced(name) ? NTSTATUS(0xC0000022)
                                   : createKey(key, access, object, index, kind, options, disposition);
    record(L"create", name, access, status);
    return status;
}

inline NTSTATUS NTAPI hookQueryValueKey(HANDLE key, PUNICODE_STRING value, ULONG kind, PVOID data, ULONG size,
                                        PULONG result) {
    NTSTATUS status = queryValueKey(key, value, kind, data, size, result);
    std::wstring name = keyName(key) + L" : ";
    if (value) name.append(value->Buffer, value->Length / sizeof(wchar_t));
    OBJECT_ATTRIBUTES object{sizeof(object)};
    UNICODE_STRING text{USHORT(name.size() * sizeof(wchar_t)), USHORT(name.size() * sizeof(wchar_t)), name.data()};
    object.ObjectName = &text;
    record(L"value", path(&object), 0, status);
    return status;
}

// Returns a direct system call stub for an unhooked x64 ntdll export, or null if its bytes are unexpected.
inline void* stub(BYTE* code, const BYTE* function) {
    static const BYTE prologue[] = {0x4c, 0x8b, 0xd1, 0xb8};
    if (std::memcmp(function, prologue, sizeof(prologue)) != 0) return nullptr;
    std::memcpy(code, function, 8);
    code[8] = 0x0f;
    code[9] = 0x05;
    code[10] = 0xc3;
    return code;
}

inline bool patch(BYTE* function, void* target) {
    BYTE jump[12] = {0x48, 0xb8};
    std::memcpy(jump + 2, &target, sizeof(target));
    jump[10] = 0xff;
    jump[11] = 0xe0;
    DWORD old;
    if (!VirtualProtect(function, sizeof(jump), PAGE_EXECUTE_READWRITE, &old)) return false;
    std::memcpy(function, jump, sizeof(jump));
    VirtualProtect(function, sizeof(jump), old, &old);
    return FlushInstructionCache(GetCurrentProcess(), function, sizeof(jump)) != 0;
}

inline std::wstring sid(TOKEN_INFORMATION_CLASS kind) {
    HANDLE token;
    if (!OpenThreadToken(GetCurrentThread(), TOKEN_QUERY, TRUE, &token) &&
        !OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) return L"";
    alignas(8) BYTE buffer[512];
    DWORD size;
    std::wstring text;
    if (GetTokenInformation(token, kind, buffer, sizeof(buffer), &size)) {
        PSID value = kind == TokenUser ? reinterpret_cast<TOKEN_USER*>(buffer)->User.Sid
                                       : reinterpret_cast<TOKEN_APPCONTAINER_INFORMATION*>(buffer)->TokenAppContainer;
        LPWSTR raw;
        if (value && ConvertSidToStringSidW(value, &raw)) {
            text = raw;
            LocalFree(raw);
        }
    }
    CloseHandle(token);
    return text;
}

// Installs the hooks once. Returns false and changes nothing if any stub has an unexpected layout.
inline bool install(const std::wstring& denyPath) {
    auto ntdll = GetModuleHandleW(L"ntdll.dll");
    const char* names[] = {"NtOpenKey", "NtOpenKeyEx", "NtCreateKey", "NtQueryValueKey", "NtQueryKey"};
    BYTE* functions[std::size(names)];
    for (size_t i = 0; i < std::size(names); ++i) {
        functions[i] = reinterpret_cast<BYTE*>(GetProcAddress(ntdll, names[i]));
        if (!functions[i]) return false;
    }
    auto code = static_cast<BYTE*>(VirtualAlloc(nullptr, 4096, MEM_COMMIT | MEM_RESERVE, PAGE_EXECUTE_READWRITE));
    if (!code) return false;
    void* calls[std::size(names)];
    for (size_t i = 0; i < std::size(names); ++i) {
        calls[i] = stub(code + 16 * i, functions[i]);
        if (!calls[i]) return false;
    }
    entries = new std::wstring;
    user = new std::wstring(sid(TokenUser));
    container = new std::wstring(sid(TokenAppContainerSid));
    deny = new std::wstring(denyPath);
    std::memcpy(&openKey, &calls[0], sizeof(void*));
    std::memcpy(&openKeyEx, &calls[1], sizeof(void*));
    std::memcpy(&createKey, &calls[2], sizeof(void*));
    std::memcpy(&queryValueKey, &calls[3], sizeof(void*));
    std::memcpy(&queryKey, &calls[4], sizeof(void*));
    void* hooks[] = {reinterpret_cast<void*>(&hookOpenKey), reinterpret_cast<void*>(&hookOpenKeyEx),
                     reinterpret_cast<void*>(&hookCreateKey), reinterpret_cast<void*>(&hookQueryValueKey)};
    for (size_t i = 0; i < std::size(hooks); ++i) {
        if (!patch(functions[i], hooks[i])) return false;
    }
    return true;
}

inline std::string take() {
    AcquireSRWLockExclusive(&lock);
    std::wstring text;
    text.swap(*entries);
    ReleaseSRWLockExclusive(&lock);
    std::string utf8;
    for (wchar_t ch : text) utf8 += ch == L'\n' || (ch >= L' ' && ch <= L'~') ? char(ch) : '?';
    return utf8;
}
}

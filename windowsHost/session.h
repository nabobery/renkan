#pragma once
#define NOMINMAX
#include <windows.h>
#include <winternl.h>
#include <userenv.h>
#include <aclapi.h>
#include <sddl.h>
#include "ac_access.h"
#include <cstring>
#include <filesystem>
#include <fstream>
#include <string>
#include <iostream>
#include <memory>
#include <vector>
#include <stdexcept>

namespace fs = std::filesystem;
using std::string;
using std::wstring;

inline void require(bool ok, const char* operation, DWORD error = 0) {
    if (!ok) throw std::runtime_error(string(operation) + " " + std::to_string(error));
}

inline void check(BOOL ok, const char* operation) {
    if (!ok) require(false, operation, GetLastError());
}

struct Close {
    void operator()(HANDLE h) const { CloseHandle(h); }
};
using Handle = std::unique_ptr<void, Close>;

inline Handle own(HANDLE h, const char* operation) {
    check(h && h != INVALID_HANDLE_VALUE, operation);
    return Handle(h);
}

inline wstring uniqueName() {
    GUID guid;
    require(SUCCEEDED(CoCreateGuid(&guid)), "GUID");
    wchar_t text[40];
    require(StringFromGUID2(guid, text, 40) == 39, "format GUID");
    wstring name = L"renkan.test.";
    for (auto ch : wstring(text)) {
        if (iswxdigit(ch)) name += static_cast<wchar_t>(towlower(ch));
    }
    return name;
}

inline wstring sidText(PSID sid) {
    LPWSTR text;
    check(ConvertSidToStringSidW(sid, &text), "SID");
    std::unique_ptr<void, decltype(&LocalFree)> buffer(text, LocalFree);
    return text;
}

inline std::vector<BYTE> tokenInfo(HANDLE token, TOKEN_INFORMATION_CLASS kind) {
    DWORD size = 0;
    GetTokenInformation(token, kind, nullptr, 0, &size);
    require(size && size <= 65536, "token length");
    std::vector<BYTE> value(size);
    check(GetTokenInformation(token, kind, value.data(), size, &size), "token information");
    return value;
}

inline auto privateDirectoryDescriptor() {
    auto user = tokenInfo(GetCurrentProcessToken(), TokenUser);
    auto sid = reinterpret_cast<TOKEN_USER*>(user.data())->User.Sid;
    auto acl = L"D:P(A;OICI;FA;;;SY)(A;OICI;FA;;;" + sidText(sid) + L")";
    PSECURITY_DESCRIPTOR raw;
    check(ConvertStringSecurityDescriptorToSecurityDescriptorW(acl.c_str(), SDDL_REVISION_1, &raw, nullptr),
          "private directory ACL");
    return std::unique_ptr<void, decltype(&LocalFree)>(raw, LocalFree);
}

inline void privateDirectory(const fs::path& path) {
    auto descriptor = privateDirectoryDescriptor();
    SECURITY_ATTRIBUTES security{sizeof(security), descriptor.get(), FALSE};
    check(CreateDirectoryW(path.c_str(), &security), "private session");
}

inline void grant(const fs::path& path, PSID sid, DWORD rights) {
    EXPLICIT_ACCESS_W access{};
    access.grfAccessPermissions = rights;
    access.grfAccessMode = GRANT_ACCESS;
    access.grfInheritance = SUB_CONTAINERS_AND_OBJECTS_INHERIT;
    BuildTrusteeWithSidW(&access.Trustee, sid);
    PACL original, updated;
    PSECURITY_DESCRIPTOR sd;
    auto err = GetNamedSecurityInfoW(path.c_str(), SE_FILE_OBJECT, DACL_SECURITY_INFORMATION,
                                     nullptr, nullptr, &original, nullptr, &sd);
    require(err == ERROR_SUCCESS, "read ACL", err);
    std::unique_ptr<void, decltype(&LocalFree)> descriptor(sd, LocalFree);
    err = SetEntriesInAclW(1, &access, original, &updated);
    require(err == ERROR_SUCCESS, "compose ACL", err);
    std::unique_ptr<void, decltype(&LocalFree)> acl(updated, LocalFree);
    err = SetNamedSecurityInfoW(const_cast<LPWSTR>(path.c_str()), SE_FILE_OBJECT,
                                DACL_SECURITY_INFORMATION, nullptr, nullptr, updated, nullptr);
    require(err == ERROR_SUCCESS, "grant ACL", err);
}

inline void inject(const string& mode, const string& stage) {
    if (mode == "fail-" + stage) throw std::runtime_error("injected " + stage);
}

using Sid = std::unique_ptr<void, decltype(&FreeSid)>;

inline DWORD attributes(HANDLE entry) {
    FILE_ATTRIBUTE_TAG_INFO info;
    check(GetFileInformationByHandleEx(entry, FileAttributeTagInfo, &info, sizeof(info)), "inspect session entry");
    return info.FileAttributes;
}

inline Handle openDirectory(const fs::path& path, DWORD rights = 0) {
    auto root = own(CreateFileW(path.c_str(), FILE_LIST_DIRECTORY | FILE_READ_ATTRIBUTES | rights, FILE_SHARE_READ,
                    nullptr, OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr),
                    "open session directory");
    require((attributes(root.get()) & (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY)) ==
            FILE_ATTRIBUTE_DIRECTORY, "unsafe session directory");
    return root;
}

inline Handle openChild(HANDLE directory, wstring name, DWORD rights) {
    require(!name.empty() && name != L"." && name != L".." && name.find_first_of(L"\\/:") == wstring::npos &&
            name.size() <= USHRT_MAX / sizeof(wchar_t), "invalid child name");
    auto bytes = USHORT(name.size() * sizeof(wchar_t));
    UNICODE_STRING relative{bytes, bytes, name.data()};
    OBJECT_ATTRIBUTES object;
    InitializeObjectAttributes(&object, &relative, 0, directory, nullptr);
    IO_STATUS_BLOCK io{};
    HANDLE raw;
    auto status = NtOpenFile(&raw, rights | FILE_READ_ATTRIBUTES | SYNCHRONIZE, &object, &io, FILE_SHARE_READ,
                             FILE_OPEN_REPARSE_POINT | FILE_SYNCHRONOUS_IO_NONALERT);
    require(NT_SUCCESS(status), "open child", RtlNtStatusToDosError(status));
    return Handle(raw);
}

template<class Visit>
void entryNames(HANDLE directory, Visit visit) {
    std::vector<BYTE> buffer(8192);
    auto kind = FileIdBothDirectoryRestartInfo;
    while (GetFileInformationByHandleEx(directory, kind, buffer.data(), DWORD(buffer.size()))) {
        kind = FileIdBothDirectoryInfo;
        auto* item = reinterpret_cast<FILE_ID_BOTH_DIR_INFO*>(buffer.data());
        for (;;) {
            wstring name(item->FileName, item->FileNameLength / sizeof(wchar_t));
            if (name != L"." && name != L"..") visit(name, item->FileAttributes);
            if (!item->NextEntryOffset) break;
            item = reinterpret_cast<FILE_ID_BOTH_DIR_INFO*>(reinterpret_cast<BYTE*>(item) + item->NextEntryOffset);
        }
    }
    check(GetLastError() == ERROR_NO_MORE_FILES, "enumerate session");
}

template<class Visit>
void children(HANDLE directory, Visit visit) {
    entryNames(directory, [&](const wstring& name, DWORD flags) {
        DWORD rights = DELETE;
        if (flags & FILE_ATTRIBUTE_DIRECTORY) rights |= FILE_LIST_DIRECTORY;
        auto child = openChild(directory, name, rights);
        visit(child.get(), name);
    });
}

inline bool isDumpName(const wstring& name) {
    auto dot = name.rfind(L'.');
    if (dot == wstring::npos) return false;
    for (auto suffix : {L".dmp", L".mdmp", L".hdmp", L".dump", L".hprof", L".cab"}) {
        if (_wcsicmp(name.c_str() + dot, suffix) == 0) return true;
    }
    return false;
}

inline void removeEntry(HANDLE entry, const wstring& name) {
    DWORD flags = attributes(entry);
    if ((flags & FILE_ATTRIBUTE_DIRECTORY) && !(flags & FILE_ATTRIBUTE_REPARSE_POINT)) {
        children(entry, removeEntry);
    } else if (!(flags & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) && isDumpName(name)) {
        std::cout << "session dump found\n";
    }
    require(((attributes(entry) ^ flags) & FILE_ATTRIBUTE_REPARSE_POINT) == 0, "session entry changed");
    if (flags & FILE_ATTRIBUTE_READONLY) {
        FILE_DISPOSITION_INFO_EX remove{FILE_DISPOSITION_FLAG_DELETE | FILE_DISPOSITION_FLAG_POSIX_SEMANTICS |
                                        FILE_DISPOSITION_FLAG_IGNORE_READONLY_ATTRIBUTE};
        check(SetFileInformationByHandle(entry, FileDispositionInfoEx, &remove, sizeof(remove)),
              "remove read-only session entry");
        return;
    }
    FILE_DISPOSITION_INFO remove{TRUE};
    check(SetFileInformationByHandle(entry, FileDispositionInfo, &remove, sizeof(remove)), "remove session entry");
}

inline fs::path packageDirectory(const wstring& name) {
    wchar_t local[MAX_PATH];
    auto length = GetEnvironmentVariableW(L"LOCALAPPDATA", local, MAX_PATH);
    require(length && length < MAX_PATH, "local app data");
    return fs::path(local) / "Packages" / name;
}

struct AcFolders {
    wstring paths;
    unsigned count = 0;
    // Set for the helper mode, which refuses the launch on any subfolder the probe suite would find unsafe.
    bool enforce = false;

    void inspect(HANDLE parent, const wstring& container, PSID user, const wstring& prefix = L"", unsigned depth = 0) {
        entryNames(parent, [&](const wstring& name, DWORD flags) {
            if (!(flags & FILE_ATTRIBUTE_DIRECTORY)) return;
            require(depth < 16 && count < 64 && paths.size() + prefix.size() + name.size() < 8192,
                    "AC inventory limit");
            auto folder = openChild(parent, name, READ_CONTROL | FILE_LIST_DIRECTORY);
            require((attributes(folder.get()) & (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY)) ==
                    FILE_ATTRIBUTE_DIRECTORY, "unsafe AC subfolder");
            auto relative = prefix + name;
            string label;
            for (auto ch : relative) {
                require(ch >= 32 && ch <= 126 && ch != L'|', "unsupported AC folder name");
                label += static_cast<char>(ch);
            }
            PACL acl;
            PSECURITY_DESCRIPTOR raw;
            auto status = GetSecurityInfo(folder.get(), SE_FILE_OBJECT, DACL_SECURITY_INFORMATION,
                                          nullptr, nullptr, &acl, nullptr, &raw);
            require(status == ERROR_SUCCESS, "read AC child DACL", status);
            std::unique_ptr<void, decltype(&LocalFree)> descriptor(raw, LocalFree);
            SECURITY_DESCRIPTOR_CONTROL control;
            DWORD revision;
            check(GetSecurityDescriptorControl(raw, &control, &revision), "read AC child protection");
            bool inherited = !(control & SE_DACL_PROTECTED) && acl && acl->AceCount == 2;
            bool systemFull = false, userFull = false, containerAllow = !acl;
            for (DWORD i = 0; acl && i < acl->AceCount; ++i) {
                void* entry;
                check(GetAce(acl, i, &entry), "read AC child ACE");
                auto ace = static_cast<ACCESS_ALLOWED_ACE*>(entry);
                if (ace->Header.AceType == ACCESS_DENIED_ACE_TYPE) continue;
                require(ace->Header.AceType == ACCESS_ALLOWED_ACE_TYPE, "unsupported AC child ACE");
                auto sid = &ace->SidStart;
                if (ace->Mask && containerTrustee(sidText(sid), container)) containerAllow = true;
                if (!(ace->Header.AceFlags & INHERITED_ACE) || (ace->Header.AceFlags & INHERIT_ONLY_ACE) ||
                    ace->Mask != FILE_ALL_ACCESS) continue;
                if (IsWellKnownSid(sid, WinLocalSystemSid)) systemFull = true;
                if (EqualSid(sid, user)) userFull = true;
            }
            std::cout << "AC child " << count++ << "=" << label << " inherited="
                      << (inherited && systemFull && userFull) << " containerAllow=" << containerAllow << "\n";
            require(!enforce || safeAcChild(inherited, systemFull, userFull, containerAllow), "unsafe AC child ACL");
            paths += relative + L'|';
            inspect(folder.get(), container, user, relative + L'\\', depth + 1);
        });
    }
};

inline bool protectProfileStorage(const fs::path& storage, const wstring& name, PSID container, AcFolders& folders) {
    std::error_code error;
    bool matches = fs::equivalent(storage, packageDirectory(name) / "AC", error);
    require(matches, "unexpected AC directory", DWORD(error.value()));
    auto directory = openDirectory(storage, READ_CONTROL | WRITE_DAC);
    auto descriptor = privateDirectoryDescriptor();
    BOOL present, defaulted;
    PACL expected;
    check(GetSecurityDescriptorDacl(descriptor.get(), &present, &expected, &defaulted), "get private DACL");
    require(present && expected, "missing private DACL");
    auto status = SetSecurityInfo(directory.get(), SE_FILE_OBJECT,
                                  DACL_SECURITY_INFORMATION | PROTECTED_DACL_SECURITY_INFORMATION,
                                  nullptr, nullptr, expected, nullptr);
    if (status == ERROR_ACCESS_DENIED) return false;
    require(status == ERROR_SUCCESS, "set AC DACL", status);

    PACL actual;
    PSECURITY_DESCRIPTOR raw;
    status = GetSecurityInfo(directory.get(), SE_FILE_OBJECT, DACL_SECURITY_INFORMATION,
                             nullptr, nullptr, &actual, nullptr, &raw);
    require(status == ERROR_SUCCESS, "read AC DACL", status);
    std::unique_ptr<void, decltype(&LocalFree)> readback(raw, LocalFree);
    SECURITY_DESCRIPTOR_CONTROL control;
    DWORD revision;
    check(GetSecurityDescriptorControl(raw, &control, &revision), "read AC protection");
    require((control & SE_DACL_PROTECTED) && actual && actual->AceCount == expected->AceCount, "unexpected AC DACL");
    for (DWORD i = 0; i < expected->AceCount; ++i) {
        void *wanted, *found;
        check(GetAce(expected, i, &wanted), "get private ACE");
        check(GetAce(actual, i, &found), "read AC ACE");
        auto size = static_cast<ACE_HEADER*>(wanted)->AceSize;
        require(static_cast<ACE_HEADER*>(found)->AceSize == size && std::memcmp(wanted, found, size) == 0,
                "unexpected AC ACE");
    }
    auto user = tokenInfo(GetCurrentProcessToken(), TokenUser);
    folders.inspect(directory.get(), sidText(container), reinterpret_cast<TOKEN_USER*>(user.data())->User.Sid);
    std::cout << "AC children=" << folders.count << "\n";
    return true;
}

inline void cleanup(HANDLE session, const wstring& name) {
    const bool marked = name.size() == 48 && name.substr(44) == L".sid";
    require((marked || name.size() == 44) && name.substr(0, 12) == L"renkan.test." &&
            name.substr(12, 32).find_first_not_of(L"0123456789abcdef") == wstring::npos, "session name");
    PSID sid;
    require(SUCCEEDED(DeriveAppContainerSidFromAppContainerName(name.c_str(), &sid)), "derive SID");
    Sid owned(sid, FreeSid);
    auto mapping = L"Software\\Classes\\Local Settings\\Software\\Microsoft\\Windows\\CurrentVersion\\"
                   L"AppContainer\\Mappings\\" + sidText(sid);
    require(!(attributes(session) & FILE_ATTRIBUTE_REPARSE_POINT), "unsafe session root");
    children(session, removeEntry);
    HRESULT result = DeleteAppContainerProfile(name.c_str());
    require(SUCCEEDED(result) || result == HRESULT_FROM_WIN32(ERROR_NOT_FOUND) ||
            result == HRESULT_FROM_WIN32(ERROR_FILE_NOT_FOUND), "delete profile", result);
    HKEY key;
    auto status = RegOpenKeyExW(HKEY_CURRENT_USER, mapping.c_str(), 0, KEY_READ, &key);
    if (status == ERROR_SUCCESS) RegCloseKey(key);
    require(status == ERROR_FILE_NOT_FOUND, "profile remains", status);
    require(!fs::exists(packageDirectory(name)), "profile data remains");
    FILE_DISPOSITION_INFO remove{TRUE};
    check(SetFileInformationByHandle(session, FileDispositionInfo, &remove, sizeof(remove)), "remove session");
}

inline void cleanup(const fs::path& directory) {
    auto session = openDirectory(directory, DELETE);
    cleanup(session.get(), directory.filename().wstring());
}

inline void recover(const fs::path& sessions) {
    auto root = openDirectory(sessions);
    children(root.get(), [](HANDLE session, const wstring& name) {
        cleanup(session, name);
        std::cout << "recovered\n";
    });
}

inline void verifyRuntimeAcl(const fs::path& image, PSID sid) {
    PACL dacl;
    PSECURITY_DESCRIPTOR sd;
    auto error = GetNamedSecurityInfoW((image / L"bin\\server\\jvm.dll").c_str(), SE_FILE_OBJECT,
                                       DACL_SECURITY_INFORMATION, nullptr, nullptr, &dacl, nullptr, &sd);
    require(error == ERROR_SUCCESS, "read JVM ACL", error);
    std::unique_ptr<void, decltype(&LocalFree)> descriptor(sd, LocalFree);
    require(dacl != nullptr, "missing JVM ACL");
    bool found = false;
    for (DWORD i = 0; i < dacl->AceCount; ++i) {
        void* entry;
        check(GetAce(dacl, i, &entry), "JVM ACE");
        auto ace = static_cast<ACCESS_ALLOWED_ACE*>(entry);
        if (ace->Header.AceType != ACCESS_ALLOWED_ACE_TYPE || !EqualSid(&ace->SidStart, sid)) continue;
        require((ace->Header.AceFlags & INHERITED_ACE) && ace->Mask == (FILE_GENERIC_READ | FILE_GENERIC_EXECUTE),
                "unexpected JVM access");
        found = true;
    }
    require(found, "missing JVM access");
}

inline bool protectedStorage(const string& mode) {
    return mode == "readonly-ac-denied" || mode == "ac-resumed";
}

inline bool readOnlyStorage(const string& mode) {
    return mode == "readonly" || mode == "readonly-profileless" || protectedStorage(mode);
}

// The mode that runs extension code. Renkan starts only this one, and it cannot choose another.
inline bool helperMode(const string& mode) {
    return mode == "helper";
}

inline Sid prepare(const fs::path& root, const fs::path& directory, const string& mode) {
    inject(mode, "profile");
    PSID raw;
    auto name = directory.filename().wstring();
    if (mode == "readonly-profileless") {
        auto result = DeriveAppContainerSidFromAppContainerName(name.c_str(), &raw);
        require(SUCCEEDED(result), "derive profileless SID", result);
        std::cout << "profile=derived\n";
    } else {
        auto result = CreateAppContainerProfile(name.c_str(), name.c_str(), L"Renkan probe", nullptr, 0, &raw);
        require(SUCCEEDED(result), "create profile", result);
    }
    Sid sid(raw, FreeSid);
    inject(mode, "acl");
    auto image = directory / "image";
    auto scratch = directory / L"読";
    require(fs::create_directory(image) && fs::create_directory(scratch), "session layout");
    grant(image, raw, FILE_GENERIC_READ | FILE_GENERIC_EXECUTE);
    // A helper runs extension code, so it gets no writable storage.
    const bool readOnly = readOnlyStorage(mode) || helperMode(mode);
    grant(scratch, raw, FILE_GENERIC_READ | (readOnly ? FILE_GENERIC_EXECUTE : FILE_GENERIC_WRITE));
    if (mode == "check" || mode == "lpac" || mode == "lpac-empty" || mode == "lowered" || mode == "lowered-native") {
        auto shared = directory / "shared";
        require(fs::create_directory(shared), "new shared fixture");
        BYTE packages[SECURITY_MAX_SID_SIZE];
        DWORD size = sizeof(packages);
        check(CreateWellKnownSid(WinBuiltinAnyPackageSid, nullptr, packages, &size), "packages SID");
        grant(shared, packages, FILE_GENERIC_READ);
        std::ofstream(shared / "canary", std::ios::binary).put('*');
        require(fs::file_size(shared / "canary") == 1, "shared canary");
    }
    // A helper's runtime holds the helper's classes and no probe code.
    fs::copy(root / (helperMode(mode) ? "helper-image" : "image"), image, fs::copy_options::recursive);
    if (helperMode(mode)) fs::copy_file(root / "helper.jar", image / "helper.jar");
    verifyRuntimeAcl(image, raw);
    return sid;
}

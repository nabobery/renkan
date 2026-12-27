#pragma once
#define NOMINMAX
#include <windows.h>
#include <userenv.h>
#include <aclapi.h>
#include <sddl.h>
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

inline void privateDirectory(const fs::path& path) {
    auto user = tokenInfo(GetCurrentProcessToken(), TokenUser);
    auto sid = reinterpret_cast<TOKEN_USER*>(user.data())->User.Sid;
    auto acl = L"D:P(A;OICI;FA;;;SY)(A;OICI;FA;;;" + sidText(sid) + L")";
    PSECURITY_DESCRIPTOR raw;
    check(ConvertStringSecurityDescriptorToSecurityDescriptorW(acl.c_str(), SDDL_REVISION_1, &raw, nullptr),
          "private directory ACL");
    std::unique_ptr<void, decltype(&LocalFree)> descriptor(raw, LocalFree);
    SECURITY_ATTRIBUTES security{sizeof(security), raw, FALSE};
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

inline void cleanup(const fs::path& directory) {
    auto name = directory.filename().wstring();
    require(name.size() == 44 && name.substr(0, 12) == L"renkan.test." &&
            name.find_first_not_of(L"0123456789abcdef", 12) == wstring::npos, "session name");
    PSID sid;
    require(SUCCEEDED(DeriveAppContainerSidFromAppContainerName(name.c_str(), &sid)), "derive SID");
    Sid owned(sid, FreeSid);
    auto mapping = L"Software\\Classes\\Local Settings\\Software\\Microsoft\\Windows\\CurrentVersion\\"
                   L"AppContainer\\Mappings\\" + sidText(sid);
    wchar_t local[MAX_PATH];
    auto length = GetEnvironmentVariableW(L"LOCALAPPDATA", local, MAX_PATH);
    require(length && length < MAX_PATH, "local app data");
    auto package = fs::path(local) / "Packages" / name;
    auto reparse = [](const fs::path& path) {
        require(!(GetFileAttributesW(path.c_str()) & FILE_ATTRIBUTE_REPARSE_POINT), "unsafe session path");
    };
    reparse(directory);
    for (auto& entry : fs::recursive_directory_iterator(directory)) reparse(entry.path());
    for (auto& entry : fs::directory_iterator(directory)) fs::remove_all(entry.path());
    HRESULT result = DeleteAppContainerProfile(name.c_str());
    require(SUCCEEDED(result) || result == HRESULT_FROM_WIN32(ERROR_NOT_FOUND) ||
            result == HRESULT_FROM_WIN32(ERROR_FILE_NOT_FOUND), "delete profile", result);
    HKEY key;
    auto status = RegOpenKeyExW(HKEY_CURRENT_USER, mapping.c_str(), 0, KEY_READ, &key);
    if (status == ERROR_SUCCESS) RegCloseKey(key);
    require(status == ERROR_FILE_NOT_FOUND, "profile remains", status);
    require(!fs::exists(package), "profile data remains");
    require(fs::remove(directory), "remove session");
}

inline void recover(const fs::path& sessions) {
    require(!(GetFileAttributesW(sessions.c_str()) & FILE_ATTRIBUTE_REPARSE_POINT), "unsafe sessions root");
    for (auto& entry : fs::directory_iterator(sessions)) {
        cleanup(entry.path());
        std::cout << "recovered\n";
    }
}

inline Sid prepare(const fs::path& root, const fs::path& directory, const string& mode) {
    inject(mode, "profile");
    PSID raw;
    auto name = directory.filename().wstring();
    auto result = CreateAppContainerProfile(name.c_str(), name.c_str(), L"Renkan probe", nullptr, 0, &raw);
    require(SUCCEEDED(result), "create profile", result);
    Sid sid(raw, FreeSid);
    inject(mode, "acl");
    auto image = directory / "image";
    auto scratch = directory / L"読";
    require(fs::create_directory(image) && fs::create_directory(scratch), "session layout");
    grant(image, raw, FILE_GENERIC_READ | FILE_GENERIC_EXECUTE);
    grant(scratch, raw, FILE_GENERIC_READ | FILE_GENERIC_WRITE);
    if (mode == "check" || mode == "lpac") {
        auto shared = directory / "shared";
        require(fs::create_directory(shared), "new shared fixture");
        BYTE packages[SECURITY_MAX_SID_SIZE];
        DWORD size = sizeof(packages);
        check(CreateWellKnownSid(WinBuiltinAnyPackageSid, nullptr, packages, &size), "packages SID");
        grant(shared, packages, FILE_GENERIC_READ);
        std::ofstream(shared / "canary", std::ios::binary).put('*');
        require(fs::file_size(shared / "canary") == 1, "shared canary");
    }
    fs::copy(root / "image", image, fs::copy_options::recursive);
    return sid;
}

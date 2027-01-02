#pragma once
#include <string_view>

inline bool containerTrustee(std::wstring_view sid, std::wstring_view container) {
    return sid == container || sid == L"S-1-15-2-1" || sid == L"S-1-15-2-2" ||
           sid.rfind(L"S-1-15-3-", 0) == 0;
}

// Whether a subfolder of the protected AC folder may stay while a helper runs: its list is exactly what it inherits
// from the AC folder (not protected, two entries, full access for SYSTEM and for the user), and it grants the
// container, the packages and every capability nothing.
inline bool safeAcChild(bool inheritsOnly, bool systemFull, bool userFull, bool containerAllow) {
    return inheritsOnly && systemFull && userFull && !containerAllow;
}

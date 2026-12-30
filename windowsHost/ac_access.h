#pragma once
#include <string_view>

inline bool containerTrustee(std::wstring_view sid, std::wstring_view container) {
    return sid == container || sid == L"S-1-15-2-1" || sid == L"S-1-15-2-2" ||
           sid.rfind(L"S-1-15-3-", 0) == 0;
}

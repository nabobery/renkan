#pragma once
#include <string_view>

inline bool containerTrustee(std::wstring_view sid, std::wstring_view container) {
    return sid == container;
}

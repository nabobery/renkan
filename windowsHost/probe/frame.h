#pragma once
#include <string>
#include <string_view>

template<class Write>
bool writeFrame(std::string_view report, Write write) {
    if (report.empty() || report.size() > 8192) return false;
    std::string bytes(4, '\0');
    bytes[2] = static_cast<char>(report.size() >> 8);
    bytes[3] = static_cast<char>(report.size() & 0xff);
    bytes.append(report);
    return write(bytes);
}

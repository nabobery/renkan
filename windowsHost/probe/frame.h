#pragma once
#include <string>
#include <string_view>

template<class Write>
bool writeFrame(std::string_view report, Write write) {
    std::string header(4, '\0');
    header[0] = static_cast<char>(report.size() >> 24);
    header[1] = static_cast<char>(report.size() >> 16);
    header[2] = static_cast<char>(report.size() >> 8);
    header[3] = static_cast<char>(report.size() & 0xff);
    return write(header) && write(report);
}

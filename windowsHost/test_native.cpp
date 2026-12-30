#include "ac_access.h"
#include "probe/frame.h"
#include <iostream>

int main() {
    constexpr auto container = L"S-1-15-2-1234";
    bool passed = true;
    for (auto sid : {container, L"S-1-15-2-1", L"S-1-15-2-2", L"S-1-15-3-1", L"S-1-15-3-1024-1234"}) {
        if (!containerTrustee(sid, container)) {
            std::wcerr << L"Missed AC grant to " << sid << L"\n";
            passed = false;
        }
    }
    for (auto sid : {L"S-1-5-18", L"S-1-15-2-12345", L"S-1-15-30-1"}) {
        if (containerTrustee(sid, container)) {
            std::wcerr << L"Unexpected AC grant to " << sid << L"\n";
            passed = false;
        }
    }

    std::string report(258, 'x');
    unsigned calls = 0;
    std::string bytes;
    bool sent = writeFrame(report, [&](std::string_view part) {
        ++calls;
        bytes.append(part);
        return true;
    });
    if (!sent || calls != 1 || bytes != std::string("\0\0\1\2", 4) + report) {
        std::wcerr << L"Expected a single complete frame, got " << calls << L" writes\n";
        passed = false;
    }
    for (auto size : {0u, 8193u}) {
        if (writeFrame(std::string(size, 'x'), [](std::string_view) { return true; })) {
            std::wcerr << L"Accepted invalid report size " << size << L"\n";
            passed = false;
        }
    }
    if (!passed) return 1;
    std::cout << "PASS AC trustee checks and single-write bootstrap frame\n";
    return 0;
}

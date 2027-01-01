#include "probe/lower.h"
#include "probe/trace.h"
#include "ac_access.h"
#include "probe/frame.h"
#include "relay.h"
#include <iostream>

namespace {

struct FakeType {
    NTSTATUS status;
    const wchar_t* name;
};

// Builds a ProcessHandleInformation snapshot that claims `count` entries and holds the given ones.
std::vector<BYTE> snapshot(ULONG_PTR count, const std::vector<std::pair<HANDLE, ULONG>>& entries) {
    std::vector<BYTE> data(offsetof(lower::HandleSnapshot, entries) + (count + 1) * sizeof(lower::HandleEntry));
    auto table = reinterpret_cast<lower::HandleSnapshot*>(data.data());
    table->count = count;
    for (size_t i = 0; i < entries.size(); ++i) {
        table->entries[i].value = entries[i].first;
        table->entries[i].type = entries[i].second;
    }
    data.resize(offsetof(lower::HandleSnapshot, entries) + entries.size() * sizeof(lower::HandleEntry));
    return data;
}

bool match(const std::vector<BYTE>& data, const std::map<HANDLE, FakeType>& types, std::vector<HANDLE>& found) {
    auto typeOf = [&](HANDLE handle, void* info, ULONG size) -> NTSTATUS {
        if (size < sizeof(PUBLIC_OBJECT_TYPE_INFORMATION)) return NTSTATUS(0xC0000004);
        auto known = types.find(handle);
        const FakeType type = known == types.end() ? FakeType{0, L"Key"} : known->second;
        auto name = reinterpret_cast<PUBLIC_OBJECT_TYPE_INFORMATION*>(info);
        USHORT bytes = USHORT(wcslen(type.name) * sizeof(wchar_t));
        name->TypeName = {bytes, bytes, const_cast<wchar_t*>(type.name)};
        return type.status;
    };
    return lower::matchHandles(data.data(), data.size(), L"Key", typeOf, found);
}

HANDLE h(ULONG_PTR value) {
    return reinterpret_cast<HANDLE>(value);
}

lower::Gate permitted() {
    lower::Gate gate;
    gate.reverted = gate.closed = gate.jvmRequired = gate.jvmLoaded = true;
    gate.winsock = 0;
    gate.after.primary = true;
    gate.after.capabilities = 0;
    gate.after.keys = {true, 0, 0};
    gate.after.tokens = {true, 3, 0};
    gate.after.threads = {0, 4, 0, 0};
    return gate;
}

bool handleChecks() {
    bool passed = true;
    auto expect = [&](bool ok, const char* what) {
        if (!ok) {
            std::cerr << "Handle scan: " << what << "\n";
            passed = false;
        }
    };
    constexpr NTSTATUS ok = 0, denied = NTSTATUS(0xC0000022), vanished = NTSTATUS(lower::invalidHandle);
    std::vector<HANDLE> found;
    std::map<HANDLE, FakeType> types{{h(4), {ok, L"Key"}}, {h(8), {ok, L"Token"}}, {h(12), {ok, L"Key"}}};
    expect(match(snapshot(3, {{h(4), 1}, {h(8), 2}, {h(12), 1}}), types, found) &&
           found == std::vector<HANDLE>{h(4), h(12)}, "missed Key handles");
    types[h(4)] = {vanished, L"Key"};
    expect(match(snapshot(2, {{h(4), 1}, {h(12), 1}}), types, found) && found == std::vector<HANDLE>{h(12)},
           "a handle closed during the scan must be skipped");
    types[h(4)] = {denied, L"Key"};
    expect(!match(snapshot(2, {{h(4), 1}, {h(12), 1}}), types, found), "accepted a handle whose type query failed");
    types[h(4)] = {ok, L"Key"};
    expect(!match(snapshot(3, {{h(4), 1}, {h(12), 1}}), types, found), "accepted a count past the buffer");
    std::vector<BYTE> header(sizeof(ULONG_PTR));
    expect(!match(header, types, found), "accepted a buffer shorter than the header");

    constexpr size_t mib = 1024 * 1024;
    expect(lower::grownSize(64 * 1024, 100) == 128 * 1024, "buffer must at least double");
    expect(lower::grownSize(64 * 1024, 300000) == 300000 + 4096, "buffer must fit the reported size");
    expect(lower::grownSize(3 * mib, ULONG(3 * mib + 1)) == 4 * mib, "buffer must stop at 4 MiB");
    expect(lower::grownSize(4 * mib, ULONG(4 * mib - 10)) == 0, "buffer grew past 4 MiB");
    expect(lower::grownSize(64 * 1024, ULONG(4 * mib)) == 0, "accepted a snapshot over 4 MiB");
    return passed;
}

bool gateChecks() {
    bool passed = true;
    auto expect = [&](const lower::Gate& gate, const std::string& reasons, const char* what) {
        auto actual = lower::refusals(gate);
        if (actual != reasons) {
            std::cerr << "Gate " << what << ": expected \"" << reasons << "\", got \"" << actual << "\"\n";
            passed = false;
        }
    };
    expect(permitted(), "", "complete lowering");
    auto native = permitted();
    native.jvmRequired = native.jvmLoaded = false;
    native.winsock = -1;
    expect(native, "", "native lowering");
    struct Case {
        const char* what;
        void (*change)(lower::Gate&);
        const char* reasons;
    };
    const Case cases[] = {
        {"not reverted", [](lower::Gate& g) { g.reverted = false; }, "revert"},
        {"not closed", [](lower::Gate& g) { g.closed = false; }, "close"},
        {"impersonating", [](lower::Gate& g) { g.after.primary = false; }, "token"},
        {"capable thread", [](lower::Gate& g) { g.after.capabilities = 1; }, "token"},
        {"key handle", [](lower::Gate& g) { g.after.keys.count = 1; }, "key handles"},
        {"unlisted keys", [](lower::Gate& g) { g.after.keys.listed = false; }, "key handles"},
        {"capable token handle", [](lower::Gate& g) { g.after.tokens.matched = 1; }, "token handles"},
        {"unlisted tokens", [](lower::Gate& g) { g.after.tokens.listed = false; }, "token handles"},
        {"impersonating thread", [](lower::Gate& g) { g.after.threads.impersonating = 1; }, "threads"},
        {"thread error", [](lower::Gate& g) { g.after.threads.errors = 1; }, "threads"},
        {"no thread snapshot", [](lower::Gate& g) { g.after.threads.error = 5; }, "threads"},
        {"no threads", [](lower::Gate& g) { g.after.threads.count = 0; }, "threads"},
        {"JVM not loaded", [](lower::Gate& g) { g.jvmLoaded = false; }, "jvm"},
        {"Winsock failed", [](lower::Gate& g) { g.winsock = 10091; }, "winsock"},
        {"Winsock missing", [](lower::Gate& g) { g.winsock = -1; }, "winsock"},
    };
    for (const auto& item : cases) {
        auto gate = permitted();
        item.change(gate);
        expect(gate, item.reasons, item.what);
    }
    return passed;
}


bool relayChecks() {
    bool passed = true;
    auto expect = [&](bool ok, const char* what) {
        if (!ok) {
            std::cerr << "Relay: " << what << "\n";
            passed = false;
        }
    };
    constexpr auto unread = relay::unreadPipeBytes;
    expect(relay::withinRunningBound(1000 + unread, 1000), "bytes the pipe may hold must pass while the helper runs");
    expect(!relay::withinRunningBound(1001 + unread, 1000), "a write beyond the pipe's buffer must fail");
    expect(relay::settle(1000, 1000) == relay::Accounting::Exact, "relayed bytes must not count as stored");
    expect(relay::settle(1001, 1000) == relay::Accounting::Stored, "one byte beyond the relayed ones must count as stored");
    expect(relay::settle(999, 1000) == relay::Accounting::Inconclusive, "fewer written than relayed must not pass");
    expect(relay::deliveredAll(true, 1000, 1000), "bytes that all reached Renkan must count as delivered");
    expect(!relay::deliveredAll(true, 1000, 999), "a byte that never reached Renkan must not count as delivered");
    expect(!relay::deliveredAll(false, 1000, 1000), "output not read to its end must not count as delivered");
    expect(relay::startedBefore(999, 1000), "a parent that started first must be taken");
    expect(!relay::startedBefore(1000, 1000), "a parent that started in the launcher's tick must be refused");
    expect(!relay::startedBefore(1001, 1000), "a parent that started after the launcher must be refused");
    expect(relay::verdict("", "") == "pass" && relay::verdictStatus("", "") == 0, "a helper every check passed must pass");
    expect(relay::verdict("", "storage accounting") == "inconclusive storage accounting" &&
           relay::verdictStatus("", "storage accounting") == 4, "an undecided check must not pass");
    expect(relay::verdict("folder changed", "storage accounting") == "fail folder changed" &&
           relay::verdictStatus("folder changed", "storage accounting") == 2, "a failed check must fail whatever else held");
    expect(safeAcChild(true, true, true, false), "an AC child that only inherits must be safe");
    expect(!safeAcChild(false, true, true, false), "an AC child with a list of its own must be unsafe");
    expect(!safeAcChild(true, false, true, false) && !safeAcChild(true, true, false, false),
           "an AC child without full access for SYSTEM and the user must be unsafe");
    expect(!safeAcChild(true, true, true, true), "an AC child that grants the container must be unsafe");

    std::vector<relay::Target> targets;
    expect(relay::parseTargets(L"file:C:\\a b\\db|hkcu:Software\\Renkan-test", targets) && targets.size() == 2 &&
           !targets[0].registry && targets[0].path == L"C:\\a b\\db" && targets[1].registry &&
           targets[1].path == L"Software\\Renkan-test", "targets must keep their kinds and paths");
    expect(relay::parseTargets(L"", targets) && targets.empty(), "no targets must be no list");
    for (auto text : {L"file:", L"hklm:Software", L"file:a||file:b", L"file:a|", L"C:\\db"}) {
        expect(!relay::parseTargets(text, targets), "accepted a malformed target list");
    }
    std::wstring many;
    for (size_t i = 0; i <= relay::maxTargets; ++i) many += (i ? L"|" : L"") + std::wstring(L"file:x");
    expect(!relay::parseTargets(many, targets), "accepted more targets than allowed");

    std::vector<relay::Entry> before{{L"a", 1, 2, 16}, {L"a\\b", 3, 4, 32}};
    expect(relay::changes(before, {before[1], before[0]}).empty(), "the order of a listing must not count as a change");
    auto grown = before;
    grown.push_back({L"c", 0, 0, 32});
    expect(relay::changes(before, grown) == std::vector<std::wstring>{L"c"}, "missed an added entry");
    expect(relay::changes(grown, before) == std::vector<std::wstring>{L"c"}, "missed a removed entry");
    auto written = before;
    written[1].written = 5;
    expect(relay::changes(before, written) == std::vector<std::wstring>{L"a\\b"}, "missed a changed entry");
    return passed;
}

// How the launcher judges a helper from its scans and its relay's counts once it ended.
bool findingsChecks() {
    bool passed = true;
    auto expect = [&](const relay::Findings& found, const std::string& verdict, int status, const char* what) {
        if (found.verdict() != verdict || found.status() != status) {
            std::cerr << "Findings " << what << ": expected \"" << verdict << "\" " << status << ", got \"" << found.verdict()
                      << "\" " << found.status() << "\n";
            passed = false;
        }
    };
    relay::Findings whole;
    whole.scanned("", false);
    whole.ended(1000, 1000, 1000, true);
    expect(whole, "pass", 0, "of a helper read to its end");

    relay::Findings unread;
    unread.scanned("", false);
    unread.ended(1000, 1000, 1000, false);
    expect(unread, "inconclusive output delivery", 4, "of a final read that failed with matching counts");

    relay::Findings interrupted;
    interrupted.scanned("", false);
    interrupted.scanned("scan interrupted", true);
    interrupted.ended(1000, 1000, 1000, true);
    expect(interrupted, "fail scan interrupted", 2, "of Renkan dying during a later scan");
    if (interrupted.scans != 1) {
        std::cerr << "Findings: an interrupted scan counted as finished\n";
        passed = false;
    }

    relay::Findings stored;
    stored.scanned("", false);
    stored.ended(1001, 1000, 999, false);
    expect(stored, "fail storage write", 2, "of a write to storage whatever the delivery");
    return passed;
}

}  // namespace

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
    passed = handleChecks() && passed;
    passed = gateChecks() && passed;
    passed = relayChecks() && passed;
    passed = findingsChecks() && passed;
    PROCESS_MITIGATION_STRICT_HANDLE_CHECK_POLICY strict{};
    strict.RaiseExceptionOnInvalidHandleReference = strict.HandleExceptionsPermanentlyEnabled = 1;
    if (!SetProcessMitigationPolicy(ProcessStrictHandleCheckPolicy, &strict, sizeof(strict))) {
        std::cerr << "Could not enable strict handle checks: " << GetLastError() << "\n";
        passed = false;
    } else {
        DWORD flags = 0;
        if (lower::guardedHandleInformation(reinterpret_cast<HANDLE>(ULONG_PTR(0x1FFFFFFC)), flags)) {
            std::cerr << "An unused handle value reported flags " << flags << "\n";
            passed = false;
        }
    }
    if (!passed) return 1;
    std::cout << "PASS AC trustee checks, single-write bootstrap frame, handle scan, lowering gate, helper relay rules, helper findings and AC child rules\n";
    return 0;
}

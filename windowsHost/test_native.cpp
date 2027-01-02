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

// Answers type queries from `types`, as it stands at each query. A handle it does not list is a Key.
auto fakeType(const std::map<HANDLE, FakeType>& types) {
    return [&types](HANDLE handle, void* info, ULONG size) -> NTSTATUS {
        if (size < sizeof(PUBLIC_OBJECT_TYPE_INFORMATION)) return NTSTATUS(0xC0000004);
        auto known = types.find(handle);
        const FakeType type = known == types.end() ? FakeType{0, L"Key"} : known->second;
        auto name = reinterpret_cast<PUBLIC_OBJECT_TYPE_INFORMATION*>(info);
        USHORT bytes = USHORT(wcslen(type.name) * sizeof(wchar_t));
        name->TypeName = {bytes, bytes, const_cast<wchar_t*>(type.name)};
        return type.status;
    };
}

struct FakeTypeRow {
    const wchar_t* name;
    UCHAR index;
};

size_t aligned(size_t offset) {
    return (offset + sizeof(ULONG_PTR) - 1) & ~(sizeof(ULONG_PTR) - 1);
}

size_t tableSize(const std::vector<FakeTypeRow>& rows) {
    size_t size = aligned(sizeof(ULONG));
    for (const auto& row : rows) {
        size = aligned(size + sizeof(lower::ObjectTypeEntry) + (wcslen(row.name) + 1) * sizeof(wchar_t));
    }
    return size;
}

// Writes an ObjectTypesInformation table at data as Windows lays it out: a count, then each entry aligned to a
// pointer with its name and a terminator right after it. The names point into data.
void writeTypeTable(BYTE* data, const std::vector<FakeTypeRow>& rows) {
    ULONG count = ULONG(rows.size());
    memcpy(data, &count, sizeof(count));
    size_t offset = aligned(sizeof(ULONG));
    for (const auto& row : rows) {
        lower::ObjectTypeEntry entry{};
        USHORT bytes = USHORT(wcslen(row.name) * sizeof(wchar_t));
        BYTE* name = data + offset + sizeof(entry);
        entry.name = {bytes, USHORT(bytes + sizeof(wchar_t)), reinterpret_cast<PWSTR>(name)};
        entry.index = row.index;
        memcpy(data + offset, &entry, sizeof(entry));
        memcpy(name, row.name, bytes + sizeof(wchar_t));
        offset = aligned(offset + sizeof(entry) + bytes + sizeof(wchar_t));
    }
}

// Builds a table with writeTypeTable. The names point into the returned buffer, so it must not be copied.
std::vector<BYTE> typeTable(const std::vector<FakeTypeRow>& rows) {
    std::vector<BYTE> data(tableSize(rows));
    writeTypeTable(data.data(), rows);
    return data;
}

// Rewrites the first entry of a table built by typeTable.
template <class Change>
void changeFirst(std::vector<BYTE>& table, Change change) {
    lower::ObjectTypeEntry entry;
    memcpy(&entry, table.data() + aligned(sizeof(ULONG)), sizeof(entry));
    change(entry);
    memcpy(table.data() + aligned(sizeof(ULONG)), &entry, sizeof(entry));
}

bool indexOf(const std::vector<BYTE>& table, const wchar_t* type, ULONG& index, size_t size = size_t(-1)) {
    index = 0;
    return lower::typeIndex(table.data(), (std::min)(size, table.size()), type, index);
}

bool match(const std::vector<BYTE>& data, ULONG index, std::vector<HANDLE>& found) {
    return lower::matchHandles(data.data(), data.size(), index, found);
}

// Closes through closeIfStill with `types` as the type table, recording every handle it tries to close.
// A handle in `refused` fails to close.
lower::Closing closeListed(const std::vector<HANDLE>& listed, const std::map<HANDLE, FakeType>& types,
                         std::vector<HANDLE>& attempted, const std::vector<HANDLE>& refused = {}) {
    attempted.clear();
    return lower::closeIfStill(listed, L"Key", fakeType(types), [&](HANDLE handle) {
        attempted.push_back(handle);
        return std::find(refused.begin(), refused.end(), handle) == refused.end();
    });
}

HANDLE h(ULONG_PTR value) {
    return reinterpret_cast<HANDLE>(value);
}

// Answers a type table query like NtQueryObject: it asks for `room` bytes, then writes `rows` and reports
// `reported` bytes, or the table's own size when reported is 0.
auto typesQuery(const std::vector<FakeTypeRow>& rows, size_t room = 0, size_t reported = 0, unsigned* calls = nullptr) {
    return [rows, room, reported, calls](void* data, ULONG size, ULONG* needed) -> NTSTATUS {
        if (calls) ++*calls;
        size_t wanted = (std::max)(room, tableSize(rows));
        if (size < wanted) {
            *needed = ULONG(wanted);
            return lower::lengthMismatch;
        }
        writeTypeTable(static_cast<BYTE*>(data), rows);
        *needed = ULONG(reported ? reported : tableSize(rows));
        return 0;
    };
}

// Answers a handle snapshot query like NtQueryInformationProcess with the bytes of `table`, reporting `reported`
// bytes, or the table's own size when reported is 0.
auto snapshotQuery(std::vector<BYTE> table, size_t reported = 0) {
    return [table, reported](void* data, ULONG size, ULONG* needed) -> NTSTATUS {
        if (size < table.size()) {
            *needed = ULONG(table.size());
            return lower::lengthMismatch;
        }
        memcpy(data, table.data(), table.size());
        *needed = ULONG(reported ? reported : table.size());
        return 0;
    };
}

bool queryChecks() {
    bool passed = true;
    auto expect = [&](bool ok, const char* what) {
        if (!ok) {
            std::cerr << "Handle query: " << what << "\n";
            passed = false;
        }
    };
    constexpr ULONG key = 44, file = 37;
    const std::vector<FakeTypeRow> rows{{L"File", UCHAR(file)}, {L"Key", UCHAR(key)}};
    auto handles = snapshot(2, {{h(4), key}, {h(8), file}});
    std::vector<HANDLE> found;
    unsigned calls = 0;
    expect(lower::listHandles(L"Key", typesQuery(rows, 100000, 0, &calls), snapshotQuery(handles), found) &&
           found == std::vector<HANDLE>{h(4)} && calls == 2, "a query that needs a larger buffer must be retried");
    auto always = [](ULONG needed) {
        return [needed](void*, ULONG, ULONG* reported) -> NTSTATUS {
            *reported = needed;
            return lower::lengthMismatch;
        };
    };
    expect(!lower::listHandles(L"Key", always(ULONG(5 * 1024 * 1024)), snapshotQuery(handles), found),
           "accepted a type table past the buffer limit");
    expect(!lower::listHandles(L"Key", always(0), snapshotQuery(handles), found),
           "kept growing past the buffer limit");
    expect(!lower::listHandles(L"Key", typesQuery(rows), always(ULONG(5 * 1024 * 1024)), found),
           "accepted a handle snapshot past the buffer limit");
    auto denied = [](void*, ULONG, ULONG*) -> NTSTATUS { return NTSTATUS(0xC0000022); };
    expect(!lower::listHandles(L"Key", denied, snapshotQuery(handles), found), "accepted a refused type query");
    auto empty = [](void*, ULONG, ULONG* needed) -> NTSTATUS {
        *needed = 0;
        return 0;
    };
    expect(!lower::listHandles(L"Key", empty, snapshotQuery(handles), found), "accepted a type table of no bytes");
    expect(!lower::listHandles(L"Key", typesQuery(rows, 0, 64 * 1024 + 1), snapshotQuery(handles), found),
           "accepted a type table longer than its buffer");
    size_t first = aligned(sizeof(ULONG)) + sizeof(lower::ObjectTypeEntry) + 5 * sizeof(wchar_t);
    expect(!lower::listHandles(L"Key", typesQuery(rows, 0, first), snapshotQuery(handles), found),
           "read a type table past the bytes Windows returned");
    auto three = snapshot(3, {{h(4), key}, {h(8), key}, {h(12), key}});
    expect(!lower::listHandles(L"Key", typesQuery(rows), snapshotQuery(three, three.size() - sizeof(lower::HandleEntry)),
                               found),
           "read a handle snapshot past the bytes Windows returned");
    expect(!lower::listHandles(L"Key", typesQuery(rows), empty, found), "accepted a handle snapshot of no bytes");
    return passed;
}

// Opens a real key and creates an event, and checks that the live listing shows the key, not the event, and
// that the key is gone once closed.
bool liveChecks() {
    bool passed = true;
    auto expect = [&](bool ok, const char* what) {
        if (!ok) {
            std::cerr << "Live handles: " << what << "\n";
            passed = false;
        }
    };
    std::vector<HANDLE> keys;
    auto listed = [&](HANDLE value) { return std::find(keys.begin(), keys.end(), value) != keys.end(); };
    HKEY key = nullptr;
    LSTATUS opened = RegOpenKeyExW(HKEY_CURRENT_USER, L"Software", 0, KEY_READ, &key);
    HANDLE event = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    expect(opened == ERROR_SUCCESS && event, "could not open HKCU Software or create an event");
    if (opened == ERROR_SUCCESS && event) {
        expect(lower::handles(L"Key", keys), "Windows refused the listing");
        expect(listed(key), "an open key was not listed");
        expect(!listed(event), "an event was listed as a key");
        std::vector<HANDLE> events;
        expect(lower::handles(L"Event", events) && std::find(events.begin(), events.end(), event) != events.end(),
               "an open event was not listed");
        HANDLE value = key;
        RegCloseKey(key);
        key = nullptr;
        expect(lower::handles(L"Key", keys) && !listed(value), "a closed key was still listed");
    }
    if (key) RegCloseKey(key);
    if (event) CloseHandle(event);
    return passed;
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
    constexpr ULONG key = 44, file = 37;
    const std::vector<FakeTypeRow> windows{{L"Type", 2}, {L"File", UCHAR(file)}, {L"Token", 5}, {L"Key", UCHAR(key)}};
    auto table = typeTable(windows);
    ULONG index = 0;
    expect(indexOf(table, L"Key", index) && index == key, "missed the Key type index");
    expect(indexOf(table, L"Token", index) && index == 5, "missed the Token type index");
    expect(!indexOf(table, L"Event", index), "found a type the table lacks");
    expect(!indexOf(table, L"Key", index, table.size() - 1), "accepted a table cut inside its last name");
    expect(!indexOf(table, L"Key", index, 2), "accepted a table shorter than its count");
    expect(!indexOf(typeTable({{L"Key", 44}, {L"Key", 45}}), L"Key", index), "accepted a type listed twice");
    expect(!indexOf(typeTable({{L"Key", 44}, {L"File", 44}}), L"Key", index), "accepted an index given twice");
    expect(!indexOf(typeTable({{L"Key", 1}}), L"Key", index), "accepted an index below 2");
    auto extra = typeTable({{L"Key", 44}});
    ULONG claimed = 2;
    memcpy(extra.data(), &claimed, sizeof(claimed));
    expect(!indexOf(extra, L"Key", index), "accepted a count past the table");
    auto longer = typeTable({{L"Key", 44}, {L"File", 37}});
    changeFirst(longer, [](lower::ObjectTypeEntry& entry) { entry.name.Length = USHORT(entry.name.MaximumLength + 2); });
    expect(!indexOf(longer, L"Key", index), "accepted a name longer than its room");
    auto odd = typeTable({{L"Key", 44}, {L"File", 37}});
    changeFirst(odd, [](lower::ObjectTypeEntry& entry) { entry.name.Length = 5; });
    expect(!indexOf(odd, L"Key", index), "accepted a name of odd length");
    auto moved = typeTable({{L"Key", 44}, {L"File", 37}});
    changeFirst(moved, [](lower::ObjectTypeEntry& entry) { entry.name.Buffer += 1; });
    expect(!indexOf(moved, L"Key", index), "accepted a name outside the layout Windows writes");

    std::vector<HANDLE> found;
    expect(match(snapshot(3, {{h(4), key}, {h(8), 5}, {h(12), key}}), key, found) &&
           found == std::vector<HANDLE>{h(4), h(12)}, "missed Key handles");
    expect(!match(snapshot(3, {{h(4), key}, {h(12), key}}), key, found), "accepted a count past the buffer");
    std::vector<BYTE> header(sizeof(ULONG_PTR));
    expect(!match(header, key, found), "accepted a buffer shorter than the header");

    // Another thread closes the first Key and Windows gives its value to a File before the scan reaches it.
    std::vector<HANDLE> attempted;
    std::map<HANDLE, FakeType> live{{h(4), {ok, L"File"}}, {h(8), {ok, L"Key"}}, {h(12), {ok, L"File"}}};
    expect(match(snapshot(3, {{h(4), key}, {h(8), key}, {h(12), file}}), key, found) &&
           found == std::vector<HANDLE>{h(4), h(8)}, "a reused first Key hid a later Key");
    auto closing = closeListed(found, live, attempted);
    expect(attempted == std::vector<HANDLE>{h(8)} && closing.closed == 1 && closing.skipped == 1,
           "closed a Key value reused for a File");
    // Another thread closes the first File and Windows gives its value to a Key before the scan reaches it.
    live = {{h(4), {ok, L"Key"}}, {h(8), {ok, L"File"}}, {h(12), {ok, L"Key"}}};
    expect(match(snapshot(3, {{h(4), file}, {h(8), file}, {h(12), key}}), key, found) &&
           found == std::vector<HANDLE>{h(12)}, "a reused first File listed Files as keys");
    closing = closeListed(found, live, attempted);
    expect(attempted == std::vector<HANDLE>{h(12)} && closing.closed == 1 && closing.skipped == 0,
           "closed a File listed beside a reused first File");

    live = {{h(4), {ok, L"Key"}}, {h(8), {ok, L"File"}}, {h(12), {vanished, L"Key"}}};
    closing = closeListed({h(4), h(8), h(12)}, live, attempted);
    expect(attempted == std::vector<HANDLE>{h(4)}, "closed a value that no longer names a key");
    expect(closing.closed == 1 && closing.skipped == 2 && closing.failed == 0, "miscounted skipped handles");
    live[h(8)] = {denied, L"Key"};
    closing = closeListed({h(4), h(8)}, live, attempted);
    expect(attempted == std::vector<HANDLE>{h(4)}, "closed a handle whose type query failed");
    expect(closing.closed == 1 && closing.skipped == 0 && closing.failed == 1, "a failed type query must fail");
    closing = closeListed({h(4), h(16)}, live, attempted, {h(16)});
    expect(attempted == std::vector<HANDLE>{h(4), h(16)}, "skipped a handle that still names a key");
    expect(closing.closed == 1 && closing.skipped == 0 && closing.failed == 1, "a failed close must fail");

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
    whole.scanned("", "", false, false);
    whole.ended(1000, 1000, 1000, true);
    expect(whole, "pass", 0, "of a helper read to its end");

    relay::Findings unread;
    unread.scanned("", "", false, false);
    unread.ended(1000, 1000, 1000, false);
    expect(unread, "inconclusive output delivery", 4, "of a final read that failed with matching counts");

    relay::Findings interrupted;
    interrupted.scanned("", "", false, false);
    interrupted.scanned("scan interrupted", "", true, false);
    interrupted.ended(1000, 1000, 1000, true);
    expect(interrupted, "fail scan interrupted", 2, "of Renkan dying during a later scan");
    if (interrupted.scans != 1) {
        std::cerr << "Findings: an interrupted scan counted as finished\n";
        passed = false;
    }

    relay::Findings stored;
    stored.scanned("", "", false, false);
    stored.ended(1001, 1000, 999, false);
    expect(stored, "fail storage write", 2, "of a write to storage whatever the delivery");

    relay::Findings unseen;
    unseen.scanned("", "no threads", false, false);
    unseen.ended(1000, 1000, 1000, true);
    expect(unseen, "fail no threads", 2, "of a running helper a scan could not see");

    relay::Findings ending;
    ending.scanned("", "", false, false);
    ending.scanned("", "no threads", false, true);
    ending.ended(1000, 1000, 1000, true);
    expect(ending, "pass", 0, "of a helper that ended during a later scan");
    if (ending.scans != 1) {
        std::cerr << "Findings: a scan the helper ended during counted as finished\n";
        passed = false;
    }

    relay::Findings caught;
    caught.scanned("", "", false, false);
    caught.scanned("registry handles", "no threads", false, true);
    caught.ended(1000, 1000, 1000, true);
    expect(caught, "fail registry handles", 2, "of what a scan found on a helper that then ended");
    return passed;
}

// How the launcher reads its wait for a scan, whatever ended the wait first.
bool scanWaitChecks() {
    bool passed = true;
    auto expect = [&](relay::ScanWait actual, relay::ScanWait expected, const char* what) {
        if (actual != expected) {
            std::cerr << "Scan wait " << what << ": expected " << int(expected) << ", got " << int(actual) << "\n";
            passed = false;
        }
    };
    using relay::ScanWait;
    expect(relay::scanWait(false, false, true), ScanWait::Finished, "of a scan that finished");
    expect(relay::scanWait(false, true, true), ScanWait::Finished, "of a scan that finished as the helper ended");
    expect(relay::scanWait(false, true, false), ScanWait::HelperEnded, "of a scan the helper ended during");
    expect(relay::scanWait(true, false, true), ScanWait::RenkanGone, "of a scan Renkan died during");
    expect(relay::scanWait(false, false, false), ScanWait::Failed, "of a scan past its deadline");

    auto keep = [&](ScanWait wait, const std::string& found, const std::string& thrown, const std::string& refused,
                    const std::string& unseen, bool finished, const char* what) {
        relay::FoundSoFar soFar;
        if (!found.empty()) soFar.refuse(found);
        auto kept = relay::keep(wait, soFar, thrown);
        if (kept.refused != refused || kept.unseen != unseen || kept.finished != finished) {
            std::cerr << "Scan kept " << what << ": got \"" << kept.refused << "\" \"" << kept.unseen << "\" "
                      << kept.finished << "\n";
            passed = false;
        }
    };
    keep(ScanWait::Finished, "", "", "", "", true, "of a scan that finished");
    keep(ScanWait::HelperEnded, "registry handles", "", "registry handles", "helper ended during the scan", false,
         "of a scan that found something and was still looking as the helper ended");
    keep(ScanWait::HelperEnded, "", "", "", "helper ended during the scan", false, "of a scan the helper ended during");
    keep(ScanWait::Finished, "capable tokens", "handle table", "capable tokens", "scan handle table", false,
         "of a scan that found something and then threw");
    keep(ScanWait::Failed, "", "", "scan timeout", "", false, "of a scan past its deadline");
    keep(ScanWait::Failed, "pipes or sockets", "", "pipes or sockets", "", false, "of a scan that found something and then ran past its deadline");
    keep(ScanWait::RenkanGone, "", "", "scan interrupted", "", false, "of a scan Renkan died during");

    relay::Findings lost;
    lost.scanned("", "", false, false);
    relay::FoundSoFar late;
    late.refuse("registry handles");
    auto kept = relay::keep(ScanWait::HelperEnded, late, "");
    lost.scanned(kept.refused, kept.unseen, kept.parentGone, true);
    lost.ended(1000, 1000, 1000, true);
    if (lost.verdict() != "fail registry handles") {
        std::cerr << "Scan kept: a violation found before the helper ended was lost: " << lost.verdict() << "\n";
        passed = false;
    }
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
    passed = queryChecks() && passed;
    passed = liveChecks() && passed;
    passed = gateChecks() && passed;
    passed = relayChecks() && passed;
    passed = findingsChecks() && passed;
    passed = scanWaitChecks() && passed;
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
        auto unused = lower::closeIfStill({reinterpret_cast<HANDLE>(ULONG_PTR(0x1FFFFFFC))}, L"Key",
                                          lower::guardedType, lower::guardedClose);
        if (unused.closed || unused.skipped != 1 || unused.failed) {
            std::cerr << "An unused handle value was not skipped: closed=" << unused.closed
                      << " skipped=" << unused.skipped << " failed=" << unused.failed << "\n";
            passed = false;
        }
    }
    if (!passed) return 1;
    std::cout << "PASS AC trustee checks, single-write bootstrap frame, handle scan, lowering gate, helper relay rules, helper findings and AC child rules\n";
    return 0;
}

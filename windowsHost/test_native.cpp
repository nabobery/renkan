#include "probe/lower.h"
#include "probe/trace.h"
#include "ac_access.h"
#include "probe/frame.h"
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

// Lays out an ObjectTypesInformation table as Windows writes it: a count, then each entry aligned to a pointer
// with its name and a terminator right after it. The names point into the returned buffer, so it must not be copied.
std::vector<BYTE> typeTable(const std::vector<FakeTypeRow>& rows) {
    size_t size = aligned(sizeof(ULONG));
    for (const auto& row : rows) size = aligned(size + sizeof(lower::ObjectTypeEntry) + (wcslen(row.name) + 1) * sizeof(wchar_t));
    std::vector<BYTE> data(size);
    ULONG count = ULONG(rows.size());
    memcpy(data.data(), &count, sizeof(count));
    size_t offset = aligned(sizeof(ULONG));
    for (const auto& row : rows) {
        lower::ObjectTypeEntry entry{};
        USHORT bytes = USHORT(wcslen(row.name) * sizeof(wchar_t));
        BYTE* name = data.data() + offset + sizeof(entry);
        entry.name = {bytes, USHORT(bytes + sizeof(wchar_t)), reinterpret_cast<PWSTR>(name)};
        entry.index = row.index;
        memcpy(data.data() + offset, &entry, sizeof(entry));
        memcpy(name, row.name, bytes + sizeof(wchar_t));
        offset = aligned(offset + sizeof(entry) + bytes + sizeof(wchar_t));
    }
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
    std::cout << "PASS AC trustee checks, single-write bootstrap frame, handle scan and lowering gate\n";
    return 0;
}

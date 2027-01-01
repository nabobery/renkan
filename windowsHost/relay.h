#pragma once
#include <algorithm>
#include <string>
#include <tuple>
#include <vector>

// The rules the launcher's helper mode judges a helper by. The launcher relays both of the helper's pipes, so the
// job's count of written bytes includes every byte the helper wrote to its output, and the launcher counts each of
// those as it reads it. What the job counts beyond that is a write to storage, which a helper must not make.
namespace relay {

// What the helper's output pipe may hold unread, which is the size the launcher gives its buffer. A write completes
// only once all but at most this much of it has been read or buffered, so while the helper runs the job may count
// this many written bytes more than the launcher relayed. More than that is a write to storage.
constexpr unsigned long long unreadPipeBytes = 64 * 1024;

// The byte Renkan sends once it holds its own handle to the suspended helper, after which the launcher resumes it.
constexpr char resumeAck = 'G';

// The most canary targets one launch checks, and the longest list.
constexpr size_t maxTargets = 32;
constexpr size_t maxTargetText = 32 * 1024;

// The most entries one folder snapshot holds, and how deep it goes.
constexpr size_t maxTreeEntries = 4096;
constexpr unsigned maxTreeDepth = 16;

// Whether the job's count of written bytes is within the bound while the helper runs.
inline bool withinRunningBound(unsigned long long jobWrites, unsigned long long relayed) {
    return jobWrites <= relayed + unreadPipeBytes;
}

// Whether the count shows no write to storage once the helper ended and all it wrote was read. A write the system
// cancelled as the helper ended can count in neither, or only among the bytes that were read, so the job may count fewer.
inline bool nothingStored(unsigned long long jobWrites, unsigned long long relayed) {
    return jobWrites <= relayed;
}

// A file or registry key that the helper's token must be denied. A registry path is below the user's own hive.
struct Target {
    bool registry = false;
    std::wstring path;
};

// Reads targets written as `file:<path>` or `hkcu:<subkey>`, separated by `|`. Returns false for anything else,
// an empty path, or more than maxTargets or maxTargetText.
inline bool parseTargets(const std::wstring& text, std::vector<Target>& targets) {
    targets.clear();
    if (text.empty()) return true;
    if (text.size() > maxTargetText) return false;
    size_t start = 0;
    for (;;) {
        auto end = text.find(L'|', start);
        auto item = text.substr(start, end == std::wstring::npos ? std::wstring::npos : end - start);
        Target target;
        if (item.rfind(L"file:", 0) == 0) {
            target.path = item.substr(5);
        } else if (item.rfind(L"hkcu:", 0) == 0) {
            target.registry = true;
            target.path = item.substr(5);
        } else {
            return false;
        }
        if (target.path.empty() || targets.size() == maxTargets) return false;
        targets.push_back(target);
        if (end == std::wstring::npos) return true;
        start = end + 1;
    }
}

// One entry of a folder as the launcher saw it, by its path below the folder.
struct Entry {
    std::wstring path;
    unsigned long long size = 0, written = 0;
    unsigned long attributes = 0;

    bool operator<(const Entry& other) const { return path < other.path; }
    bool operator==(const Entry& other) const {
        return std::tie(path, size, written, attributes) == std::tie(other.path, other.size, other.written, other.attributes);
    }
};

// The paths that were added, removed or changed between two snapshots of one folder.
inline std::vector<std::wstring> changes(std::vector<Entry> before, std::vector<Entry> after) {
    std::sort(before.begin(), before.end());
    std::sort(after.begin(), after.end());
    std::vector<std::wstring> changed;
    size_t i = 0, j = 0;
    while (i < before.size() || j < after.size()) {
        if (j == after.size() || (i < before.size() && before[i].path < after[j].path)) {
            changed.push_back(before[i++].path);
        } else if (i == before.size() || after[j].path < before[i].path) {
            changed.push_back(after[j++].path);
        } else {
            if (!(before[i] == after[j])) changed.push_back(before[i].path);
            ++i;
            ++j;
        }
    }
    return changed;
}

}  // namespace relay

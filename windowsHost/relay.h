#pragma once
#include <algorithm>
#include <mutex>
#include <string>
#include <tuple>
#include <vector>

// The rules the launcher's helper mode judges a helper by. The launcher relays both of the helper's pipes, so the
// job's count of written bytes includes every byte the helper wrote to its output, and the launcher counts each of
// those as it reads it. What the job counts beyond that is a write to storage, which a helper must not make.
namespace relay {

// The size the launcher asks for the helper's pipe buffers. Windows treats it as advice, so the pipe may hold more or
// less than this unread. While the helper runs the job may count this many written bytes more than the launcher
// relayed before the launcher ends it. That bound is a chosen guard, not a proven one: how far a real helper's
// writes run ahead of the relay still has to be measured against real workloads. Only the exact comparison once
// the helper ended, in settle, decides whether it passed.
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

// How the job's count of written bytes compares with the bytes the launcher relayed, once the helper ended and all
// it wrote was read. Only an exact match shows the helper wrote nothing but its output. More is a write to storage.
// Fewer happens when the system cancelled a write as a helper was ended, and shows nothing either way, so it is
// inconclusive, never a pass.
enum class Accounting { Exact, Stored, Inconclusive };

inline Accounting settle(unsigned long long jobWrites, unsigned long long relayed) {
    if (jobWrites == relayed) return Accounting::Exact;
    return jobWrites > relayed ? Accounting::Stored : Accounting::Inconclusive;
}

// Whether the launcher read the helper's output to its end and every byte it read reached Renkan. A read that failed
// or was stopped leaves unread whatever the helper still wrote, and a write to Renkan that failed, once Renkan's end
// was gone, leaves bytes the launcher counted as relayed that Renkan never saw. Either way nothing the launcher read
// can vouch for all the helper wrote, even when the counts match. That is inconclusive, never a pass.
inline bool deliveredAll(bool readToEnd, unsigned long long relayed, unsigned long long delivered) {
    return readToEnd && delivered == relayed;
}

// Whether the process that started the launcher started strictly before it, by their creation times. A process that
// took Renkan's ID after Renkan ended started after the launcher did, and one that started in the same tick cannot be
// told apart from it, so both are refused.
inline bool startedBefore(unsigned long long parent, unsigned long long self) {
    return parent < self;
}

// The launcher's verdict on one helper: fail names the first check that failed, inconclusive what could not be
// decided, and pass means every check held. Its exit status is 0 only for pass.
inline std::string verdict(const std::string& refused, const std::string& inconclusive) {
    if (!refused.empty()) return "fail " + refused;
    if (!inconclusive.empty()) return "inconclusive " + inconclusive;
    return "pass";
}

inline int verdictStatus(const std::string& refused, const std::string& inconclusive) {
    return !refused.empty() ? 2 : !inconclusive.empty() ? 4 : 0;
}

// How the launcher's wait for one scan ended.
enum class ScanWait { Finished, RenkanGone, HelperEnded, Failed };

// Reads the launcher's wait for a scan. Renkan's death ends every scan. Otherwise a scan whose result is ready
// finished, however the wait ended, so what it found counts even when the helper ended before it signalled.
inline ScanWait scanWait(bool parentGone, bool helperEnded, bool ready) {
    if (parentGone) return ScanWait::RenkanGone;
    if (ready) return ScanWait::Finished;
    if (helperEnded) return ScanWait::HelperEnded;
    return ScanWait::Failed;
}

// What one scan found against the helper so far, kept as it finds it, so the launcher has it however its wait ends.
class FoundSoFar {
public:
    void refuse(const std::string& why) {
        std::lock_guard<std::mutex> hold(lock);
        if (found.empty()) found = why;
    }

    std::string refused() const {
        std::lock_guard<std::mutex> hold(lock);
        return found;
    }

private:
    mutable std::mutex lock;
    std::string found;
};

// What the launcher keeps of one scan. finished means it has the scan's own result, whose counts it reports. A scan
// that did not return its result, because the helper ended, it threw or it ran past its deadline, still fails the
// helper with what it had found against it by then.
struct Kept {
    std::string refused, unseen;
    bool parentGone = false, finished = false;
};

inline Kept keep(ScanWait wait, const FoundSoFar& soFar, const std::string& thrown) {
    Kept kept;
    kept.refused = soFar.refused();
    switch (wait) {
    case ScanWait::RenkanGone:
        kept.parentGone = true;
        kept.refused = "scan interrupted";
        break;
    case ScanWait::HelperEnded:
        kept.unseen = "helper ended during the scan";
        break;
    case ScanWait::Failed:
        if (kept.refused.empty()) kept.refused = "scan timeout";
        break;
    case ScanWait::Finished:
        if (thrown.empty()) kept.finished = true;
        else kept.unseen = "scan " + thrown;
        break;
    }
    return kept;
}

// What the launcher found on one helper: the first check that failed, the first that could not be decided, and how
// many scans finished.
struct Findings {
    std::string refused, inconclusive;
    unsigned scans = 0;

    void refuse(const std::string& why) {
        if (refused.empty()) refused = why;
    }

    void undecided(const std::string& why) {
        if (inconclusive.empty()) inconclusive = why;
    }

    // Records one scan. What it found against the helper counts always, also when Renkan died while it ran. What it
    // could not see counts only when the helper still ran as it ended, since a helper that ended leaves nothing to
    // see. Only a scan that ended with both Renkan and the helper still running counts as finished.
    void scanned(const std::string& found, const std::string& unseen, bool parentGone, bool helperGone) {
        refuse(found);
        if (!helperGone) refuse(unseen);
        if (!parentGone && !helperGone) ++scans;
    }

    // Records the relay's counts once the helper ended and its output was drained.
    void ended(unsigned long long jobWrites, unsigned long long relayed, unsigned long long delivered, bool readToEnd) {
        switch (settle(jobWrites, relayed)) {
        case Accounting::Exact:
            break;
        case Accounting::Stored:
            refuse("storage write");
            break;
        case Accounting::Inconclusive:
            undecided("storage accounting");
            break;
        }
        if (!deliveredAll(readToEnd, relayed, delivered)) undecided("output delivery");
    }

    std::string verdict() const { return relay::verdict(refused, inconclusive); }
    int status() const { return verdictStatus(refused, inconclusive); }
};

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

#pragma once
#include "session.h"
#include <chrono>

template<class T>
T query(HANDLE job, JOBOBJECTINFOCLASS kind) {
    T value{};
    check(QueryInformationJobObject(job, kind, &value, sizeof(value), nullptr), "query job");
    return value;
}

inline DWORD active(HANDLE job) {
    return query<JOBOBJECT_BASIC_ACCOUNTING_INFORMATION>(job, JobObjectBasicAccountingInformation).ActiveProcesses;
}

inline Handle makeJob(const string& mode) {
    inject(mode, "job");
    auto job = own(CreateJobObjectW(nullptr, nullptr), "create job");
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{};
    auto& basic = limits.BasicLimitInformation;
    basic.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE | JOB_OBJECT_LIMIT_ACTIVE_PROCESS |
                       JOB_OBJECT_LIMIT_JOB_MEMORY | JOB_OBJECT_LIMIT_DIE_ON_UNHANDLED_EXCEPTION;
    basic.ActiveProcessLimit = 1;
    limits.JobMemoryLimit = 256 * 1024 * 1024;
    JOBOBJECT_CPU_RATE_CONTROL_INFORMATION cpu{};
    cpu.ControlFlags = JOB_OBJECT_CPU_RATE_CONTROL_ENABLE | JOB_OBJECT_CPU_RATE_CONTROL_HARD_CAP;
    cpu.CpuRate = 2000;
    JOBOBJECT_BASIC_UI_RESTRICTIONS ui{
        JOB_OBJECT_UILIMIT_READCLIPBOARD | JOB_OBJECT_UILIMIT_WRITECLIPBOARD | JOB_OBJECT_UILIMIT_GLOBALATOMS |
        JOB_OBJECT_UILIMIT_HANDLES | JOB_OBJECT_UILIMIT_DESKTOP | JOB_OBJECT_UILIMIT_DISPLAYSETTINGS |
        JOB_OBJECT_UILIMIT_EXITWINDOWS | JOB_OBJECT_UILIMIT_SYSTEMPARAMETERS};
    check(SetInformationJobObject(job.get(), JobObjectExtendedLimitInformation, &limits, sizeof(limits)), "job limits");
    check(SetInformationJobObject(job.get(), JobObjectCpuRateControlInformation, &cpu, sizeof(cpu)), "CPU limit");
    check(SetInformationJobObject(job.get(), JobObjectBasicUIRestrictions, &ui, sizeof(ui)), "UI limits");
    auto actual = query<decltype(limits)>(job.get(), JobObjectExtendedLimitInformation);
    auto rate = query<decltype(cpu)>(job.get(), JobObjectCpuRateControlInformation);
    auto restrictions = query<decltype(ui)>(job.get(), JobObjectBasicUIRestrictions);
    auto& read = actual.BasicLimitInformation;
    std::cout << "job flags=" << read.LimitFlags << " processes=" << read.ActiveProcessLimit
              << " bytes=" << actual.JobMemoryLimit << " CPU=" << rate.CpuRate
              << " cpuFlags=" << rate.ControlFlags << " UI=" << restrictions.UIRestrictionsClass << "\n";
    require((read.LimitFlags & basic.LimitFlags) == basic.LimitFlags && read.ActiveProcessLimit == 1 &&
            actual.JobMemoryLimit == limits.JobMemoryLimit && rate.ControlFlags == cpu.ControlFlags &&
            rate.CpuRate == cpu.CpuRate && restrictions.UIRestrictionsClass == ui.UIRestrictionsClass, "job readback");
    return job;
}

inline void verify(HANDLE child, HANDLE job, PSID expected, HANDLE input, HANDLE output, PSID capability, bool lpac) {
    BOOL member;
    check(IsProcessInJob(child, job, &member), "job membership");
    require(member && active(job) == 1, "job assignment");
    PROCESS_MITIGATION_CHILD_PROCESS_POLICY policy{};
    check(GetProcessMitigationPolicy(child, ProcessChildProcessPolicy, &policy, sizeof(policy)), "child policy");
    require(policy.NoChildProcessCreation && !policy.AllowSecureProcessCreation, "child policy readback");
    HANDLE raw;
    check(OpenProcessToken(child, TOKEN_QUERY, &raw), "open token");
    Handle token(raw);
    auto app = tokenInfo(raw, TokenIsAppContainer);
    auto container = tokenInfo(raw, TokenAppContainerSid);
    auto il = tokenInfo(raw, TokenIntegrityLevel);
    auto capabilities = tokenInfo(raw, TokenCapabilities);
    auto groups = tokenInfo(raw, TokenGroups);
    auto sid = reinterpret_cast<TOKEN_APPCONTAINER_INFORMATION*>(container.data())->TokenAppContainer;
    auto level = reinterpret_cast<TOKEN_MANDATORY_LABEL*>(il.data())->Label.Sid;
    auto caps = reinterpret_cast<TOKEN_GROUPS*>(capabilities.data());
    require(*reinterpret_cast<DWORD*>(app.data()) && sid && EqualSid(sid, expected) &&
            IsWellKnownSid(level, WinLowLabelSid), "unexpected token");
    require(caps->GroupCount == (capability ? 1u : 0u), "capability count");
    if (capability) {
        require(EqualSid(caps->Groups[0].Sid, capability) && (caps->Groups[0].Attributes & SE_GROUP_ENABLED),
                "unexpected capability");
        std::wcout << L"registryRead " << sidText(capability) << L"\n";
    }
    std::wcout << L"token " << sidText(sid) << L" integrity=" << sidText(level)
               << L" capabilities=" << caps->GroupCount << L" noChild=" << policy.NoChildProcessCreation << L"\n";
    auto list = reinterpret_cast<TOKEN_GROUPS*>(groups.data());
    bool allPackages = false;
    std::wcout << L"groups";
    for (DWORD i = 0; i < list->GroupCount; ++i) {
        auto group = list->Groups[i].Sid;
        std::wcout << L" " << sidText(group);
        if (IsWellKnownSid(group, WinBuiltinAnyPackageSid)) allPackages = true;
    }
    std::wcout << L"\n";
    DWORD lessPrivileged = 0, returned;
    check(GetTokenInformation(raw, TokenIsLessPrivilegedAppContainer, &lessPrivileged, sizeof(lessPrivileged),
                              &returned), "query LPAC");
    std::cout << "LPAC=" << (lessPrivileged != 0) << " allPackages=" << allPackages << "\n";
    require((lessPrivileged != 0) == lpac && allPackages != lpac, "unexpected AppContainer privileges");
    for (auto pipe : {input, output}) {
        HANDLE copy;
        check(DuplicateHandle(child, pipe, GetCurrentProcess(), &copy, 0, FALSE, DUPLICATE_SAME_ACCESS), "pipe inheritance");
        Handle duplicate(copy);
        check(CompareObjectHandles(pipe, copy), "pipe identity");
    }
    DWORD handles;
    check(GetProcessHandleCount(child, &handles), "handle count");
    require(handles == 2, "unexpected inherited handles");
    std::cout << "verified pipes=2 suspended handles=" << handles << "\n";
}

inline void reap(HANDLE job, HANDLE child) {
    auto start = std::chrono::steady_clock::now();
    check(TerminateJobObject(job, 77), "terminate job");
    require(WaitForSingleObject(child, 5000) == WAIT_OBJECT_0, "wait for child");
    while (active(job)) {
        require(std::chrono::steady_clock::now() - start < std::chrono::seconds(5), "wait for empty job");
        SwitchToThread();
    }
    DWORD status;
    check(GetExitCodeProcess(child, &status), "exit status");
    auto elapsed = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start);
    std::cout << "reap " << elapsed.count() << " ms active=0 exit=" << status << "\n";
}

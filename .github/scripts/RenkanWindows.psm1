# Installs, launches and quits Renkan from an MSI for the Windows workflow. Runs in Windows PowerShell 5.1.

Set-StrictMode -Version 3.0
$ErrorActionPreference = 'Stop'

Add-Type -ReferencedAssemblies System.Drawing -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Text;

public static class WindowPixels {
    [StructLayout(LayoutKind.Sequential)]
    struct Rect { public int Left, Top, Right, Bottom; }

    [DllImport("user32.dll")]
    static extern bool GetWindowRect(IntPtr window, out Rect rect);

    static bool Near(Color c, int r, int g, int b) {
        return Math.Abs(c.R - r) <= 12 && Math.Abs(c.G - g) <= 12 && Math.Abs(c.B - b) <= 12;
    }

    // Returns the window's brand background, vermilion bookmark and total pixel counts, then whether it could also be
    // saved as a PNG at path, as 1 or 0.
    public static int[] Capture(IntPtr window, string path) {
        Rect rect;
        if (!GetWindowRect(window, out rect)) throw new InvalidOperationException("GetWindowRect failed");
        int width = rect.Right - rect.Left, height = rect.Bottom - rect.Top;
        if (width <= 0 || height <= 0) throw new InvalidOperationException("The window is " + width + " by " + height);
        using (var bitmap = new Bitmap(width, height))
        using (var graphics = Graphics.FromImage(bitmap)) {
            graphics.CopyFromScreen(rect.Left, rect.Top, 0, 0, bitmap.Size);
            int background = 0, vermilion = 0;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    Color c = bitmap.GetPixel(x, y);
                    if (Near(c, 0xFF, 0xF8, 0xE9) || Near(c, 0x17, 0x19, 0x20)) background++;
                    else if (Near(c, 0xFF, 0x50, 0x33)) vermilion++;
                }
            }
            int saved = 1;
            try {
                bitmap.Save(path, ImageFormat.Png);
            } catch (Exception) {
                saved = 0;
            }
            return new[] { background, vermilion, width * height, saved };
        }
    }
}

public static class InstallerDatabase {
    [DllImport("msi.dll", CharSet = CharSet.Unicode)]
    static extern uint MsiEnumRelatedProducts(string upgradeCode, uint reserved, uint index, StringBuilder product);
    [DllImport("msi.dll", CharSet = CharSet.Unicode)]
    static extern uint MsiGetProductInfo(string product, string property, StringBuilder value, ref uint length);
    [DllImport("msi.dll", CharSet = CharSet.Unicode)]
    static extern uint MsiOpenDatabase(string path, IntPtr persist, out uint database);
    [DllImport("msi.dll", CharSet = CharSet.Unicode)]
    static extern uint MsiDatabaseOpenView(uint database, string query, out uint view);
    [DllImport("msi.dll")]
    static extern uint MsiViewExecute(uint view, uint record);
    [DllImport("msi.dll")]
    static extern uint MsiViewFetch(uint view, out uint record);
    [DllImport("msi.dll", CharSet = CharSet.Unicode)]
    static extern uint MsiRecordGetString(uint record, uint field, StringBuilder value, ref uint length);
    [DllImport("msi.dll")]
    static extern uint MsiCloseHandle(uint handle);

    const uint NoMoreItems = 259;

    static void Check(uint result, string what) {
        if (result != 0) throw new InvalidOperationException(what + " failed with Windows Installer error " + result);
    }

    // The product codes of every installed product with this upgrade code.
    public static string[] RelatedProducts(string upgradeCode) {
        var products = new List<string>();
        for (uint index = 0; ; index++) {
            var product = new StringBuilder(39);
            uint result = MsiEnumRelatedProducts(upgradeCode, 0, index, product);
            if (result == NoMoreItems) return products.ToArray();
            Check(result, "MsiEnumRelatedProducts");
            products.Add(product.ToString());
        }
    }

    public static string ProductInfo(string product, string property) {
        uint length = 512;
        var value = new StringBuilder((int) length);
        Check(MsiGetProductInfo(product, property, value, ref length), "MsiGetProductInfo " + property);
        return value.ToString();
    }

    // A property from the Property table of the MSI file at path, read without installing it.
    public static string PackageProperty(string path, string property) {
        uint database, view = 0, record = 0;
        Check(MsiOpenDatabase(path, IntPtr.Zero, out database), "MsiOpenDatabase");
        try {
            Check(MsiDatabaseOpenView(database, "SELECT `Value` FROM `Property` WHERE `Property` = '" + property + "'", out view), "MsiDatabaseOpenView");
            Check(MsiViewExecute(view, 0), "MsiViewExecute");
            uint fetched = MsiViewFetch(view, out record);
            if (fetched == NoMoreItems) return null;
            Check(fetched, "MsiViewFetch");
            uint length = 512;
            var value = new StringBuilder((int) length);
            Check(MsiRecordGetString(record, 1, value, ref length), "MsiRecordGetString");
            return value.ToString();
        } finally {
            if (record != 0) MsiCloseHandle(record);
            if (view != 0) MsiCloseHandle(view);
            MsiCloseHandle(database);
        }
    }
}
'@

# The upgrade code every Renkan MSI carries. See ADR 0045.
$script:UpgradeCode = '{FB1CAA8E-AB62-42F6-A692-9D3BC74AD691}'

function Get-RenkanDataDirectory { Join-Path $env:LOCALAPPDATA 'Renkan' }

function Get-RenkanLibrary { Join-Path (Get-RenkanDataDirectory) 'library.db' }

function Get-RenkanWork {
    $work = Join-Path $env:RUNNER_TEMP 'renkan'
    $null = New-Item -ItemType Directory -Force $work
    $work
}

# The MSI's version, upgrade code and product code. Fails if its upgrade code is not Renkan's.
function Get-RenkanPackage([string] $Path) {
    $package = [pscustomobject]@{
        Path        = $Path
        Name        = Split-Path $Path -Leaf
        Version     = [InstallerDatabase]::PackageProperty($Path, 'ProductVersion')
        UpgradeCode = [InstallerDatabase]::PackageProperty($Path, 'UpgradeCode')
        ProductCode = [InstallerDatabase]::PackageProperty($Path, 'ProductCode')
        Sha256      = (Get-FileHash $Path -Algorithm SHA256).Hash.ToLowerInvariant()
    }
    if ($package.UpgradeCode -ne $script:UpgradeCode) {
        throw "$($package.Name) has upgrade code $($package.UpgradeCode), not $script:UpgradeCode"
    }
    $package
}

# Every product Windows Installer has under Renkan's upgrade code, and every entry named Renkan in Installed apps.
function Get-RenkanInstallations {
    $products = @([InstallerDatabase]::RelatedProducts($script:UpgradeCode) | ForEach-Object {
        [pscustomobject]@{ ProductCode = $_; Version = [InstallerDatabase]::ProductInfo($_, 'VersionString') }
    })
    $keys = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*',
        'HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\*',
        'HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*'
    $entries = @(Get-ItemProperty $keys -ErrorAction SilentlyContinue |
        Where-Object { $_.PSObject.Properties['DisplayName'] -and $_.DisplayName -like 'Renkan*' } |
        ForEach-Object { [pscustomobject]@{ Key = $_.PSChildName; Name = $_.DisplayName; Version = $_.DisplayVersion } })
    [pscustomobject]@{ Products = $products; Entries = $entries }
}

# Fails unless the only Renkan installed is $Package, both to Windows Installer and in Installed apps.
function Assert-OnlyInstalled($Package) {
    $installed = Get-RenkanInstallations
    $installed.Products | ForEach-Object { Write-Host "Installed product $($_.ProductCode) version $($_.Version)" }
    $installed.Entries | ForEach-Object { Write-Host "Installed apps entry $($_.Key): $($_.Name) $($_.Version)" }
    if ($installed.Products.Count -ne 1) { throw "Windows Installer has $($installed.Products.Count) Renkan products, not 1" }
    if ($installed.Products[0].ProductCode -ne $Package.ProductCode) {
        throw "The installed product is $($installed.Products[0].ProductCode), not $($Package.Name)'s $($Package.ProductCode)"
    }
    if ($installed.Products[0].Version -ne $Package.Version) {
        throw "The installed product has version $($installed.Products[0].Version), not $($Package.Version)"
    }
    if ($installed.Entries.Count -ne 1) { throw "Installed apps lists $($installed.Entries.Count) entries named Renkan, not 1" }
    if ($installed.Entries[0].Key -ne $Package.ProductCode) {
        throw "The Installed apps entry is $($installed.Entries[0].Key), not $($Package.Name)'s product code $($Package.ProductCode)"
    }
    if ($installed.Entries[0].Version -ne $Package.Version) {
        throw "The Installed apps entry has version $($installed.Entries[0].Version), not $($Package.Version)"
    }
}

function Assert-NothingInstalled {
    $installed = Get-RenkanInstallations
    if ($installed.Products.Count -or $installed.Entries.Count) {
        $found = @($installed.Products | ForEach-Object { "product $($_.ProductCode) $($_.Version)" }) +
            @($installed.Entries | ForEach-Object { "Installed apps entry $($_.Key) $($_.Name) $($_.Version)" })
        throw "Renkan is installed: $($found -join '; ')"
    }
}

# Runs msiexec quietly with a verbose log and fails, showing the log's end, unless it exits with 0.
function Invoke-Msiexec([string] $Action, [string] $Target, [string] $Log) {
    $arguments = $Action, "`"$Target`"", '/qn', '/norestart', '/l*v', "`"$Log`""
    $run = Start-Process msiexec.exe -ArgumentList $arguments -Wait -PassThru
    if ($run.ExitCode -ne 0) {
        Get-Content $Log -Tail 60 | Write-Host
        throw "msiexec $Action exited with $($run.ExitCode)"
    }
}

function Get-RenkanExecutable {
    $exe = Join-Path $env:ProgramFiles 'Renkan\Renkan.exe'
    if (-not (Test-Path $exe)) {
        $exe = Get-ChildItem $env:ProgramFiles, $env:LOCALAPPDATA -Recurse -Filter Renkan.exe -ErrorAction SilentlyContinue |
            Select-Object -First 1 -ExpandProperty FullName
    }
    $exe
}

function Get-RenkanWindow {
    Get-Process Renkan -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowTitle -eq 'Renkan' } | Select-Object -First 1
}

# True when another process has library.db open for writing. SQLite opens it sharing reads and writes, so an open
# that shares only reads is refused while it does. Renkan closes the file when the library fails to open.
function Test-LibraryHeld {
    $library = Get-RenkanLibrary
    if (-not (Test-Path $library)) { return $false }
    try {
        [System.IO.File]::Open($library, 'Open', 'Read', 'Read').Dispose()
        $false
    } catch {
        $failure = Get-InnermostException $_
        $sharingViolation = 32
        if (-not ($failure -is [System.IO.IOException]) -or ($failure.HResult -band 0xFFFF) -ne $sharingViolation) { throw }
        $true
    }
}

# The exception a .NET method threw, which PowerShell wraps.
function Get-InnermostException($Record) {
    $failure = $Record.Exception
    while ($failure.InnerException) { $failure = $failure.InnerException }
    $failure
}

# True when another process holds the lock on offline\owner.lock. Renkan takes it when its window shows and it opens
# its downloads, which it does only after the library opened and passed its checks and any upgrade.
function Test-OfflineStoreHeld {
    $lock = Join-Path (Get-RenkanDataDirectory) 'offline\owner.lock'
    if (-not (Test-Path $lock)) { return $false }
    $stream = [System.IO.File]::Open($lock, 'Open', 'ReadWrite', 'ReadWrite')
    try {
        $stream.Lock(0, 1)
        $stream.Unlock(0, 1)
        $false
    } catch {
        $failure = Get-InnermostException $_
        $lockViolation = 33
        if (-not ($failure -is [System.IO.IOException]) -or ($failure.HResult -band 0xFFFF) -ne $lockViolation) { throw }
        $true
    } finally {
        $stream.Dispose()
    }
}

# The file change counter in the header of the SQLite database at $Path, read without taking SQLite's locks.
function Get-ChangeCounter([string] $Path) {
    $stream = [System.IO.File]::Open($Path, 'Open', 'Read', 'ReadWrite, Delete')
    try {
        $header = New-Object byte[] 28
        if ($stream.Read($header, 0, 28) -ne 28) { return $null }
        ([uint32] $header[24] -shl 24) -bor ([uint32] $header[25] -shl 16) -bor ([uint32] $header[26] -shl 8) -bor [uint32] $header[27]
    } finally {
        $stream.Dispose()
    }
}

# Copies the library the running app holds to $Destination and returns whether the copy is consistent. A SQLite
# connection would take a shared lock, and the app's writes give up at once on a lock because it sets no busy timeout,
# so the file is read as a plain file. In rollback journal mode a commit writes a journal before it changes the file and
# raises the change counter, so a copy with no journal before or after it and one counter throughout saw no commit.
function Copy-RunningLibrary([string] $Destination) {
    $library = Get-RenkanLibrary
    if (Test-Path "$library-wal") { throw 'The library is in WAL mode, so a copy of library.db alone is not the library' }
    if (Test-Path "$library-journal") { return $false }
    $counter = Get-ChangeCounter $library
    $source = [System.IO.File]::Open($library, 'Open', 'Read', 'ReadWrite, Delete')
    try {
        $target = [System.IO.File]::Create($Destination)
        try { $source.CopyTo($target) } finally { $target.Dispose() }
    } finally {
        $source.Dispose()
    }
    $null -ne $counter -and -not (Test-Path "$library-journal") -and (Get-ChangeCounter $library) -eq $counter -and (Get-ChangeCounter $Destination) -eq $counter
}

# Waits until the running app has settled its downloads against the files in its data folder, as OfflineStore.reconcile
# does after it takes the downloads' lock, so that closing the window cannot cut that short. Fails if the lock is let
# go first, because the store closes when reconciliation fails.
function Wait-DownloadsSettled([string] $Label) {
    $copy = Join-Path (Get-RenkanWork) "$Label.settling.db"
    $deadline = (Get-Date).AddSeconds(60)
    $report = 'no consistent copy of the library was taken'
    while ($true) {
        if (-not (Test-OfflineStoreHeld)) { throw 'Renkan let go of the downloads lock, so it closed its downloads, before they were settled' }
        if (Copy-RunningLibrary $copy) {
            $report = & python .github/scripts/check_library_upgrade.py settled $copy (Get-RenkanDataDirectory) | Out-String
            $status = $LASTEXITCODE
            if ($status -eq 0) { break }
            if ($status -ne 4) { Write-Host $report; throw "Could not check whether the downloads are settled (exit $status)" }
        }
        if ((Get-Date) -gt $deadline) { Write-Host $report; throw 'Renkan did not settle its downloads within 60 seconds' }
        Start-Sleep -Seconds 1
    }
    if (-not (Test-OfflineStoreHeld)) { throw 'Renkan let go of the downloads lock while its downloads settled' }
    Write-Host $report.Trim()
    Remove-Item $copy
}

# Launches the installed Renkan and checks that its window shows. With -ExpectLibraryOpen it also checks that the app
# accepted the library: it holds the downloads' lock, taken only after the library opened, and library.db is open, and
# waits until it settled its downloads.
# Then it closes the window as a person would and checks that it quits with 0 and frees library.lock.
function Invoke-RenkanLaunch {
    param(
        [Parameter(Mandatory)] [string] $Label,
        [switch] $CheckWindowContent,
        [switch] $ExpectLibraryOpen
    )
    $exe = Get-RenkanExecutable
    if (-not $exe) { throw 'Renkan.exe was not installed' }
    $work = Get-RenkanWork
    Write-Host "Launching $exe ($Label)"

    $null = Start-Process -FilePath $exe -PassThru `
        -RedirectStandardOutput (Join-Path $work "$Label.out.log") -RedirectStandardError (Join-Path $work "$Label.err.log")
    try {
        $deadline = (Get-Date).AddSeconds(90)
        do {
            Start-Sleep -Seconds 2
            $window = Get-RenkanWindow
            if (-not $window -and -not (Get-Process Renkan -ErrorAction SilentlyContinue)) { throw 'Renkan exited before showing a window' }
        } until ($window -or (Get-Date) -gt $deadline)
        if (-not $window) { throw 'No window titled Renkan appeared within 90 seconds' }

        Start-Sleep -Seconds 10
        $window = Get-RenkanWindow
        if (-not $window) { throw 'The Renkan window closed after it appeared' }
        if (-not $window.Responding) { throw 'The Renkan window stopped responding' }
        Write-Host 'The Renkan window is open and responding'

        # A capture can fail while the desktop is busy, so try again for a while.
        $counts = $null
        $captureFailure = $null
        $deadline = (Get-Date).AddSeconds(30)
        do {
            $window = Get-RenkanWindow
            if (-not $window) { throw 'The Renkan window closed before it could be captured' }
            try {
                $counts = [WindowPixels]::Capture($window.MainWindowHandle, (Join-Path $work "$Label.png"))
            } catch {
                $captureFailure = (Get-InnermostException $_).Message
                Start-Sleep -Seconds 2
            }
        } until ($counts -or (Get-Date) -gt $deadline)
        if ($counts) {
            Write-Host "Brand background pixels: $($counts[0]) of $($counts[2]); vermilion pixels: $($counts[1])"
            if (-not $counts[3]) { Write-Host "::warning::Could not save the capture of the window ($Label)" }
            if ($CheckWindowContent) {
                if ($counts[0] -lt $counts[2] / 3) { throw 'The window does not show the Renkan background' }
                if ($counts[1] -lt 50) { throw 'The window does not show the Renkan logo' }
            }
        } elseif ($CheckWindowContent) {
            throw "Could not capture the window to check its content: $captureFailure"
        } else {
            Write-Host "::warning::Could not capture the window ($Label): $captureFailure"
        }

        if ($ExpectLibraryOpen) {
            # The app opens its downloads once its window shows and the library opened, so allow it a little longer.
            $deadline = (Get-Date).AddSeconds(60)
            while (-not ($accepted = Test-OfflineStoreHeld) -and (Get-Date) -lt $deadline) { Start-Sleep -Seconds 1 }
            if (-not $accepted) { throw 'Renkan did not open its downloads within 60 seconds of its window showing, so it did not accept the library' }
            if (-not (Test-LibraryHeld)) { throw 'Renkan holds the downloads lock but not library.db' }
            Write-Host 'Renkan accepted the library: it holds the downloads lock and library.db'
            Wait-DownloadsSettled $Label
        }

        # Closing the window quits as a person would: the library closes, the lock is released and the process exits with 0.
        $renkan = Get-RenkanWindow
        if (-not $renkan) { throw 'The Renkan window closed before it was asked to' }
        # The exit code of a process found with Get-Process can only be read if its handle was opened before it ended.
        $null = $renkan.Handle
        if (-not $renkan.CloseMainWindow()) { throw 'Could not ask the Renkan window to close' }
        if (-not $renkan.WaitForExit(60000)) { throw 'Renkan did not quit within 60 seconds of its window closing' }
        if ($renkan.ExitCode -ne 0) { throw "Renkan quit with exit code $($renkan.ExitCode)" }
        # The launcher may run Renkan as its own child process and exit only after that child does.
        $deadline = (Get-Date).AddSeconds(30)
        while ((Get-Process Renkan -ErrorAction SilentlyContinue) -and (Get-Date) -lt $deadline) { Start-Sleep -Milliseconds 250 }
        if (Get-Process Renkan -ErrorAction SilentlyContinue) { throw 'A Renkan process was still running 30 seconds after the app quit' }

        $lock = Join-Path (Get-RenkanDataDirectory) 'library.lock'
        if (-not (Test-Path $lock)) { throw "Renkan left no lock file at $lock" }
        $stream = [System.IO.File]::Open($lock, 'Open', 'ReadWrite', 'ReadWrite')
        try {
            $stream.Lock(0, 1)
            $stream.Unlock(0, 1)
        } finally {
            $stream.Dispose()
        }
        if (Test-LibraryHeld) { throw 'library.db is still open after Renkan quit' }
        if (Test-OfflineStoreHeld) { throw 'The downloads lock is still held after Renkan quit' }
        Write-Host 'Renkan quit with exit code 0 and library.lock is free'
        if ($ExpectLibraryOpen) {
            # A copy taken while the app ran can hold pages of a transaction that later rolled back, so check the
            # library the app closed as well.
            if (Test-Path "$(Get-RenkanLibrary)-journal") { throw 'Renkan left a rollback journal beside library.db' }
            $report = & python .github/scripts/check_library_upgrade.py settled (Get-RenkanLibrary) (Get-RenkanDataDirectory) | Out-String
            $status = $LASTEXITCODE
            Write-Host $report.Trim()
            if ($status -ne 0) { throw "The library Renkan closed is not settled (exit $status)" }
        }
    } finally {
        Get-Process Renkan -ErrorAction SilentlyContinue | Stop-Process -Force
        foreach ($stream in 'out', 'err') {
            $log = Join-Path $work "$Label.$stream.log"
            try {
                if ((Test-Path $log) -and (Get-Item $log).Length) {
                    Write-Host "Standard $stream of Renkan ($Label):"
                    Get-Content $log | Write-Host
                }
            } catch {
                Write-Host "::warning::Could not read $log`: $($_.Exception.Message)"
            }
        }
    }
}

# Snapshots the library to $Name.json in the work folder with the checker, failing if it fails.
function Save-LibrarySnapshot([string] $Database, [string] $Name) {
    $out = Join-Path (Get-RenkanWork) "$Name.json"
    # Only the path is returned: the checker's report goes to the log.
    & python .github/scripts/check_library_upgrade.py snapshot $Database $out | Write-Host
    if ($LASTEXITCODE) { throw "Could not read the library at $Database" }
    $out
}

function Invoke-LibraryCheck {
    & python .github/scripts/check_library_upgrade.py @args | Write-Host
    if ($LASTEXITCODE) { throw "The library check $($args[0]) failed" }
}

Export-ModuleMember -Function *

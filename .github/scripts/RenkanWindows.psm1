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

    // Saves the window as a PNG at path and returns its brand background, vermilion bookmark and total pixel counts.
    public static int[] Capture(IntPtr window, string path) {
        Rect rect;
        GetWindowRect(window, out rect);
        int width = rect.Right - rect.Left, height = rect.Bottom - rect.Top;
        using (var bitmap = new Bitmap(width, height))
        using (var graphics = Graphics.FromImage(bitmap)) {
            graphics.CopyFromScreen(rect.Left, rect.Top, 0, 0, bitmap.Size);
            bitmap.Save(path, ImageFormat.Png);
            int background = 0, vermilion = 0;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    Color c = bitmap.GetPixel(x, y);
                    if (Near(c, 0xFF, 0xF8, 0xE9) || Near(c, 0x17, 0x19, 0x20)) background++;
                    else if (Near(c, 0xFF, 0x50, 0x33)) vermilion++;
                }
            }
            return new[] { background, vermilion, width * height };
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
        # PowerShell wraps what a .NET method throws.
        $failure = $_.Exception
        while ($failure.InnerException) { $failure = $failure.InnerException }
        $sharingViolation = 32
        if (-not ($failure -is [System.IO.IOException]) -or ($failure.HResult -band 0xFFFF) -ne $sharingViolation) { throw }
        $true
    }
}

# Launches the installed Renkan, checks that its window shows and, with -ExpectLibraryOpen, that it holds the library
# open, then closes the window as a person would and checks that it quits with 0 and frees library.lock.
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

        $counts = $null
        try {
            $counts = [WindowPixels]::Capture($window.MainWindowHandle, (Join-Path $work "$Label.png"))
        } catch {
            Write-Host "::warning::Could not capture the window to check its content: $($_.Exception.Message)"
        }
        if ($counts) {
            Write-Host "Brand background pixels: $($counts[0]) of $($counts[2]); vermilion pixels: $($counts[1])"
            if ($CheckWindowContent) {
                if ($counts[0] -lt $counts[2] / 3) { throw 'The window does not show the Renkan background' }
                if ($counts[1] -lt 50) { throw 'The window does not show the Renkan logo' }
            }
        }

        if ($ExpectLibraryOpen) {
            # The library opens in the background as the app starts, so allow it a little longer.
            $deadline = (Get-Date).AddSeconds(30)
            while (-not ($held = Test-LibraryHeld) -and (Get-Date) -lt $deadline) { Start-Sleep -Seconds 1 }
            if (-not $held) { throw 'Renkan is running but does not hold library.db open, so it could not open the library' }
            Write-Host 'Renkan holds library.db open'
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
        Write-Host 'Renkan quit with exit code 0 and library.lock is free'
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
    & python .github/scripts/check_library_upgrade.py snapshot $Database $out
    if ($LASTEXITCODE) { throw "Could not read the library at $Database" }
    $out
}

function Invoke-LibraryCheck {
    & python .github/scripts/check_library_upgrade.py @args
    if ($LASTEXITCODE) { throw "The library check $($args[0]) failed" }
}

Export-ModuleMember -Function *

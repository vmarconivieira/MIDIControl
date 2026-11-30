$ErrorActionPreference = 'SilentlyContinue'
$ProgressPreference = 'SilentlyContinue'

$dirs = @(
    [Environment]::GetEnvironmentVariable('__P61X_D1'),
    [Environment]::GetEnvironmentVariable('__P61X_D2')
) | Where-Object { $_ -and $_.Trim().Length -gt 3 } | ForEach-Object { $_.TrimEnd('\').ToLowerInvariant() }

$targets = Get-CimInstance Win32_Process | Where-Object {
    $_.ProcessId -ne $PID -and
    $_.Name -notlike '*Setup*' -and
    $_.Name -in @('P61x Console.exe', 'pythonw.exe', 'python.exe', 'QtWebEngineProcess.exe')
}

foreach ($proc in $targets) {
    $info = ([string]$proc.ExecutablePath + ' ' + [string]$proc.CommandLine).ToLowerInvariant()
    foreach ($d in $dirs) {
        if ($info.Contains($d)) {
            Stop-Process -Id $proc.ProcessId -Force
            break
        }
    }
}

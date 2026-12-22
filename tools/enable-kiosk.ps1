param(
    [string]$Serial = '192.168.2.16:5555',
    [string]$Adb = '',
    [string]$Package = 'com.familytv.player',
    [string]$ActivityClass = 'com.familytv.player.PlayerActivity',
    [string]$ServiceClass = 'com.familytv.player.KioskAccessibilityService',
    [switch]$Disable
)

$ErrorActionPreference = 'Stop'

if (-not $Adb) {
    $sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { '' }
    if ($sdkRoot -and (Test-Path -LiteralPath (Join-Path $sdkRoot 'platform-tools/adb.exe'))) {
        $Adb = Join-Path $sdkRoot 'platform-tools/adb.exe'
    } else {
        $cmd = Get-Command adb -ErrorAction SilentlyContinue
        if ($cmd) {
            $Adb = $cmd.Source
        } elseif (Test-Path -LiteralPath 'D:\android_sdk\platform-tools\adb.exe') {
            $Adb = 'D:\android_sdk\platform-tools\adb.exe'
        } else {
            throw 'adb not found. Set ANDROID_HOME, add platform-tools to PATH, or pass -Adb.'
        }
    }
} elseif (-not (Test-Path -LiteralPath $Adb)) {
    $cmd = Get-Command $Adb -ErrorAction SilentlyContinue
    if ($cmd) {
        $Adb = $cmd.Source
    } else {
        throw "adb not found: $Adb"
    }
}

function Invoke-Adb {
    param([string[]]$Arguments)
    $output = & $Adb -s $Serial @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "adb $($Arguments -join ' ') failed: $($output -join ' ')"
    }
    return $output
}

$service = "$Package/$ServiceClass"
$activity = "$Package/$ActivityClass"
$raw = (Invoke-Adb @('shell', 'settings', 'get', 'secure',
    'enabled_accessibility_services')) -join ''
$raw = $raw.Trim()
if ($raw -eq 'null') { $raw = '' }
$services = @($raw -split ':' | Where-Object { $_ })

if ($Disable) {
    $services = @($services | Where-Object { $_ -ne $service })
    if ($services.Count -eq 0) {
        Invoke-Adb @('shell', 'settings', 'put', 'secure',
            'accessibility_enabled', '0') | Out-Null
        Invoke-Adb @('shell', 'settings', 'delete', 'secure',
            'enabled_accessibility_services') | Out-Null
    } else {
        Invoke-Adb @('shell', 'settings', 'put', 'secure',
            'enabled_accessibility_services', ($services -join ':')) | Out-Null
    }
    Write-Output "Disabled $service"
    exit 0
}

if ($services -notcontains $service) {
    $services += $service
}
Invoke-Adb @('shell', 'settings', 'put', 'secure', 'accessibility_enabled', '1') | Out-Null
Invoke-Adb @('shell', 'settings', 'put', 'secure',
    'enabled_accessibility_services', ($services -join ':')) | Out-Null
Invoke-Adb @('shell', 'cmd', 'package', 'set-home-activity', $activity) | Out-Null

Write-Output "Enabled $service"
Write-Output "Home activity: $activity"
Write-Output "Accessibility services: $($services -join ':')"

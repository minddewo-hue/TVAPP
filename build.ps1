param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$Platform = 'android-35',
    [string]$BuildTools = '35.0.0',
    [int]$UpdateTestVersion,
    [switch]$TestBuild,
    [switch]$PhoneTest,
    [switch]$Isolated
)

$ErrorActionPreference = 'Stop'
if (-not $Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
if (-not $Sdk) { throw 'Set ANDROID_HOME or pass -Sdk.' }

function Invoke-Checked {
    param([string]$Tool, [string[]]$Arguments)
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Tool exited with code $LASTEXITCODE." }
}

$sdkTools = Join-Path $Sdk "build-tools/$BuildTools"
$platformJar = Join-Path $Sdk "platforms/$Platform/android.jar"
$main = Join-Path $PSScriptRoot 'android/app/src/main'
$build = Join-Path $PSScriptRoot 'build'
$apk = Join-Path $build 'family-tv.apk'
$versionArgs = @()
if ($UpdateTestVersion -gt 0) {
    $apk = Join-Path $build 'family-tv-update-test.apk'
    $versionArgs = @('--replace-version', '--version-code', [string]$UpdateTestVersion)
}
$testPackageName = 'com.familytv.player.test'
if ($Isolated) {
    $PhoneTest = $true
    $testPackageName = 'com.familytv.player.preview'
}
$manifest = Join-Path $main 'AndroidManifest.xml'
$manifestArgs = @()
$tempManifest = $null
if ($TestBuild -or $PhoneTest) {
    $apk = Join-Path $build $(if ($PhoneTest) { 'family-tv-phone.apk' } else { 'family-tv-test.apk' })
    $tempManifest = Join-Path ([IO.Path]::GetTempPath()) ("family-tv-manifest-" + [guid]::NewGuid().ToString('N') + '.xml')
    $manifest = $tempManifest
    $manifestText = Get-Content -LiteralPath (Join-Path $main 'AndroidManifest.xml') -Raw
    $manifestText = $manifestText.Replace('package="com.familytv.player"', 'package="' + $testPackageName + '"')
    $manifestText = [regex]::Replace($manifestText, 'android:versionName="([^"]+)"', 'android:versionName="$1-test"')
    $appLabel = if ($PhoneTest) { 'Family TV Phone Test' } else { 'Family TV Test' }
    if ($Isolated) { $appLabel = 'Family TV Preview' }
    $manifestText = $manifestText.Replace('android:label="@string/app_name"', 'android:label="' + $appLabel + '"')
    $manifestText = $manifestText.Replace('<application', '<application android:debuggable="true" android:testOnly="true"')
    $manifestText = $manifestText.Replace('com.familytv.player.update', "$testPackageName.update")
    if ($Isolated) { $apk = Join-Path $build 'family-tv-preview.apk' }
    $manifestText = $manifestText.Replace('android:name=".PlayerActivity"',
        'android:name="com.familytv.player.PlayerActivity"')
    $manifestText = $manifestText.Replace('android:name=".BootReceiver"',
        'android:name="com.familytv.player.BootReceiver"')
    $manifestText = $manifestText.Replace('android:name=".FamilyDeviceAdmin"',
        'android:name="com.familytv.player.FamilyDeviceAdmin"')
    $manifestText = $manifestText.Replace('android:name=".KioskAccessibilityService"',
        'android:name="com.familytv.player.KioskAccessibilityService"')
    $manifestText = $manifestText.Replace('android:name=".UpdateFileProvider"',
        'android:name="com.familytv.player.UpdateFileProvider"')
    if ($PhoneTest) {
        # A phone must never become an Android TV launcher or kiosk device.
        $manifestText = $manifestText.Replace('android:lockTaskMode="always"', 'android:lockTaskMode="normal"')
        $manifestText = $manifestText.Replace('android:excludeFromRecents="true"', '')
        $manifestText = [regex]::Replace($manifestText,
            '(?s)<intent-filter>\s*<action android:name="android\.intent\.action\.MAIN"\s*/>\s*<category android:name="android\.intent\.category\.HOME"\s*/>\s*<category android:name="android\.intent\.category\.DEFAULT"\s*/>\s*</intent-filter>', '')
        $manifestText = [regex]::Replace($manifestText,
            '(android:name="com\.familytv\.player\.BootReceiver"\s*\r?\n\s*android:enabled=")true"', '${1}false"')
        $manifestText = $manifestText.Replace(
            'android:name="com.familytv.player.KioskAccessibilityService"',
            'android:name="com.familytv.player.KioskAccessibilityService" android:enabled="false"')
    }
    Set-Content -LiteralPath $manifest -Value $manifestText -Encoding UTF8
    $manifestArgs = @('--custom-package', 'com.familytv.player')
}
$working = Join-Path ([IO.Path]::GetTempPath()) ("family-tv-" + [guid]::NewGuid().ToString('N'))
$generated = Join-Path $working 'generated'
$classes = Join-Path $working 'classes'
$dex = Join-Path $working 'dex'
$resources = Join-Path $working 'resources.zip'
$unsigned = Join-Path $working 'unsigned.apk'
$aligned = Join-Path $working 'aligned.apk'
$androidUser = Join-Path $env:USERPROFILE '.android'
$keystore = Join-Path $androidUser 'debug.keystore'

try {
    New-Item -ItemType Directory -Force -Path $build, $generated, $classes, $dex | Out-Null

    # Load local-only deployment properties (gitignored local.properties)
    $localProps = @{}
    $localPropsFile = Join-Path $PSScriptRoot 'local.properties'
    if (Test-Path -LiteralPath $localPropsFile) {
        foreach ($line in (Get-Content -LiteralPath $localPropsFile -Encoding UTF8)) {
            $trimmed = $line.Trim()
            if (-not $trimmed -or $trimmed.StartsWith('#')) { continue }
            $idx = $trimmed.IndexOf('=')
            if ($idx -gt 0) {
                $k = $trimmed.Substring(0, $idx).Trim()
                $v = $trimmed.Substring($idx + 1).Trim()
                $localProps[$k] = $v
            }
        }
    }
    $configuredServerUrl = if ($env:TV_SERVER_URL) { $env:TV_SERVER_URL.Trim() } elseif ($localProps.ContainsKey('tv.server.url')) { $localProps['tv.server.url'] } else { '' }
    $defaultServerUrl = if ($configuredServerUrl) { $configuredServerUrl } else { 'http://192.168.1.100:8787' }
    $forceDefaultServer = if ($configuredServerUrl) { 'true' } else { 'false' }
    $updateOrigin = if ($env:TV_UPDATE_ORIGIN) { $env:TV_UPDATE_ORIGIN.Trim() } elseif ($localProps.ContainsKey('tv.update.origin')) { $localProps['tv.update.origin'] } else { '' }
    $customKeystore = if ($env:TV_KEYSTORE) { $env:TV_KEYSTORE.Trim() } elseif ($localProps.ContainsKey('tv.keystore')) { $localProps['tv.keystore'] } else { '' }
    $keyAlias = if ($env:TV_KEY_ALIAS) { $env:TV_KEY_ALIAS.Trim() } elseif ($localProps.ContainsKey('tv.key.alias')) { $localProps['tv.key.alias'] } else { 'androiddebugkey' }
    $storePass = if ($env:TV_STORE_PASS) { $env:TV_STORE_PASS } elseif ($localProps.ContainsKey('tv.store.pass')) { $localProps['tv.store.pass'] } else { 'android' }
    $keyPass = if ($env:TV_KEY_PASS) { $env:TV_KEY_PASS } elseif ($localProps.ContainsKey('tv.key.pass')) { $localProps['tv.key.pass'] } else { $storePass }
    if ($customKeystore) {
        $keystore = $customKeystore
    }
    $escapeJava = { param([string]$s) $s.Replace('\', '\\').Replace('"', '\"') }
    $buildConfigDir = Join-Path $generated 'com/familytv/player'
    New-Item -ItemType Directory -Force -Path $buildConfigDir | Out-Null
    $buildConfigCode = @"
package com.familytv.player;

final class BuildConfig {
    static final String DEFAULT_SERVER_URL = "$(& $escapeJava $defaultServerUrl)";
    static final boolean FORCE_DEFAULT_SERVER = $forceDefaultServer;
    static final String UPDATE_ORIGIN = "$(& $escapeJava $updateOrigin)";
}
"@
    [IO.File]::WriteAllText(
        (Join-Path $buildConfigDir 'BuildConfig.java'),
        $buildConfigCode,
        (New-Object Text.UTF8Encoding($false)))

    Invoke-Checked (Join-Path $sdkTools 'aapt2.exe') @(
        'compile', '--dir', (Join-Path $main 'res'), '-o', $resources)
    Invoke-Checked (Join-Path $sdkTools 'aapt2.exe') (@(
        'link', '-I', $platformJar, '--manifest', $manifest,
        '--java', $generated, '-o', $unsigned, $resources) + $versionArgs + $manifestArgs)
    $sources = @(Get-ChildItem -LiteralPath (Join-Path $main 'java'), $generated -Recurse -Filter '*.java' |
        Select-Object -ExpandProperty FullName)
    Invoke-Checked 'javac' (@('--release', '8', '-encoding', 'UTF-8', '-classpath',
        $platformJar, '-d', $classes) + $sources)
    $classesJar = Join-Path $working 'classes.jar'
    Invoke-Checked 'jar' @('cf', $classesJar, '-C', $classes, '.')
    Invoke-Checked (Join-Path $sdkTools 'd8.bat') @('--lib', $platformJar, '--min-api', '23',
        '--output', $dex, $classesJar)
    Push-Location $dex
    try {
        Invoke-Checked 'jar' @('uf', $unsigned, 'classes.dex')
    } finally {
        Pop-Location
    }
    Invoke-Checked (Join-Path $sdkTools 'zipalign.exe') @('-f', '4', $unsigned, $aligned)
    if ($customKeystore) {
        if (-not (Test-Path -LiteralPath $keystore)) {
            throw "Configured release keystore not found: $keystore"
        }
    } elseif (-not (Test-Path -LiteralPath $keystore)) {
        New-Item -ItemType Directory -Force -Path $androidUser | Out-Null
        Invoke-Checked 'keytool' @('-genkeypair', '-keystore', $keystore, '-storepass', 'android',
            '-alias', 'androiddebugkey', '-keypass', 'android', '-dname', 'CN=Android Debug,O=Android,C=US',
            '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000')
    }
    $signed = Join-Path $working 'signed.apk'
    Invoke-Checked (Join-Path $sdkTools 'apksigner.bat') @('sign', '--ks', $keystore,
        '--ks-key-alias', $keyAlias, '--ks-pass', "pass:$storePass", '--key-pass', "pass:$keyPass",
        '--out', $signed, $aligned)
    Invoke-Checked (Join-Path $sdkTools 'apksigner.bat') @('verify', $signed)
    Copy-Item -LiteralPath $signed -Destination $apk
    Write-Output $apk
} finally {
    if ($tempManifest -and (Test-Path -LiteralPath $tempManifest)) {
        Remove-Item -LiteralPath $tempManifest -Force
    }
    if (Test-Path -LiteralPath $working) {
        $resolved = (Resolve-Path -LiteralPath $working).Path
        $tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\') + '\family-tv-'
        if ($resolved.StartsWith($tempRoot, [StringComparison]::OrdinalIgnoreCase) -and
                $resolved.Substring($tempRoot.Length) -match '^[a-f0-9]{32}$') {
            Remove-Item -LiteralPath $resolved -Recurse -Force
        }
    }
}

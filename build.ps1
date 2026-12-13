param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$Platform = 'android-35',
    [string]$BuildTools = '35.0.0',
    [int]$UpdateTestVersion,
    [switch]$TestBuild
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
$manifest = Join-Path $main 'AndroidManifest.xml'
$manifestArgs = @()
$tempManifest = $null
if ($TestBuild) {
    $apk = Join-Path $build 'family-tv-test.apk'
    $tempManifest = Join-Path ([IO.Path]::GetTempPath()) ("family-tv-manifest-" + [guid]::NewGuid().ToString('N') + '.xml')
    $manifest = $tempManifest
    $manifestText = Get-Content -LiteralPath (Join-Path $main 'AndroidManifest.xml') -Raw
    $manifestText = $manifestText.Replace('package="com.familytv.player"', 'package="' + $testPackageName + '"')
    $manifestText = [regex]::Replace($manifestText, 'android:versionName="([^"]+)"', 'android:versionName="$1-test"')
    $manifestText = $manifestText.Replace('android:label="@string/app_name"', 'android:label="Family TV Test"')
    $manifestText = $manifestText.Replace('<application', '<application android:debuggable="true" android:testOnly="true"')
    $manifestText = $manifestText.Replace('com.familytv.player.update', 'com.familytv.player.test.update')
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
    Invoke-Checked (Join-Path $sdkTools 'aapt2.exe') @(
        'compile', '--dir', (Join-Path $main 'res'), '-o', $resources)
    Invoke-Checked (Join-Path $sdkTools 'aapt2.exe') (@(
        'link', '-I', $platformJar, '--manifest', $manifest,
        '--java', $generated, '-o', $unsigned, $resources) + $versionArgs + $manifestArgs)
    $sources = @(Get-ChildItem -LiteralPath (Join-Path $main 'java'), $generated -Recurse -Filter '*.java' |
        Select-Object -ExpandProperty FullName)
    Invoke-Checked 'javac' (@('--release', '8', '-encoding', 'UTF-8', '-classpath',
        $platformJar, '-d', $classes) + $sources)
    $classFiles = @(Get-ChildItem -LiteralPath $classes -Recurse -Filter '*.class' |
        Select-Object -ExpandProperty FullName)
    Invoke-Checked (Join-Path $sdkTools 'd8.bat') (@('--lib', $platformJar, '--min-api', '23',
        '--output', $dex) + $classFiles)
    Push-Location $dex
    try {
        Invoke-Checked 'jar' @('uf', $unsigned, 'classes.dex')
    } finally {
        Pop-Location
    }
    Invoke-Checked (Join-Path $sdkTools 'zipalign.exe') @('-f', '4', $unsigned, $aligned)
    if (-not (Test-Path -LiteralPath $keystore)) {
        New-Item -ItemType Directory -Force -Path $androidUser | Out-Null
        Invoke-Checked 'keytool' @('-genkeypair', '-keystore', $keystore, '-storepass', 'android',
            '-alias', 'androiddebugkey', '-keypass', 'android', '-dname', 'CN=Android Debug,O=Android,C=US',
            '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000')
    }
    $signed = Join-Path $working 'signed.apk'
    Invoke-Checked (Join-Path $sdkTools 'apksigner.bat') @('sign', '--ks', $keystore,
        '--ks-key-alias', 'androiddebugkey', '--ks-pass', 'pass:android', '--key-pass', 'pass:android',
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

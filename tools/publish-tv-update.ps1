param(
    [string]$Sdk = $env:ANDROID_HOME,
    [switch]$Bump,
    [string]$VersionName = ""
)

$ErrorActionPreference = 'Stop'
if (-not $Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
if (-not $Sdk) { throw 'Set ANDROID_HOME or pass -Sdk.' }

$root = Split-Path -Parent $PSScriptRoot
$manifestPath = Join-Path $root 'android/app/src/main/AndroidManifest.xml'

if ($Bump -or $VersionName) {
    $xml = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8
    if ($Bump) {
        $xml = [regex]::Replace($xml, 'android:versionCode="(\d+)"', {
            param($m)
            $next = [int]$m.Groups[1].Value + 1
            "android:versionCode=`"$next`""
        }, 1)
    }
    if ($VersionName) {
        $xml = [regex]::Replace($xml, 'android:versionName="[^"]+"', "android:versionName=`"$VersionName`"", 1)
    }
    [IO.File]::WriteAllText($manifestPath, $xml, (New-Object Text.UTF8Encoding($false)))
}

# Build TV and Phone APKs
& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $root 'build.ps1') -Sdk $Sdk
if ($LASTEXITCODE -ne 0) { throw "TV build failed with code $LASTEXITCODE" }
& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $root 'build.ps1') -Sdk $Sdk -PhoneTest
if ($LASTEXITCODE -ne 0) { throw "Phone build failed with code $LASTEXITCODE" }

$aapt2 = Join-Path $Sdk 'build-tools/35.0.0/aapt2.exe'
$keystore = Join-Path $env:USERPROFILE '.android/debug.keystore'
$signer = Join-Path $PSScriptRoot 'SignUpdateManifest.java'

function Publish-Channel {
    param(
        [string]$ApkPath,
        [string]$Channel
    )
    $badging = (& $aapt2 dump badging $ApkPath) -join "`n"
    if ($LASTEXITCODE -ne 0 -or $badging -notmatch "package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'") {
        throw "Could not read APK metadata from $ApkPath"
    }
    $pkg = $Matches[1]
    $code = $Matches[2]
    $ver = $Matches[3]
    $outDir = Join-Path $root "server/updates/$Channel"
    New-Item -ItemType Directory -Force -Path $outDir | Out-Null
    $targetApk = Join-Path $outDir "$Channel-$code.apk"
    $manifestOut = Join-Path $outDir 'version.json'
    Copy-Item -LiteralPath $ApkPath -Destination $targetApk -Force
    & java $signer $targetApk $code $ver $keystore "$manifestOut.next" $pkg
    if ($LASTEXITCODE -ne 0) { throw "Signing manifest failed for $Channel" }
    Move-Item -LiteralPath "$manifestOut.next" -Destination $manifestOut -Force
    Write-Host "Published $Channel ($pkg) v$ver ($code) -> $outDir"
}

Publish-Channel -ApkPath (Join-Path $root 'build/family-tv.apk') -Channel 'family-tv'
Publish-Channel -ApkPath (Join-Path $root 'build/family-tv-phone.apk') -Channel 'family-tv-phone'

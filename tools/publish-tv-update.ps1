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
$localProps = @{}
$localPropsFile = Join-Path $root 'local.properties'
if (Test-Path -LiteralPath $localPropsFile) {
    foreach ($line in (Get-Content -LiteralPath $localPropsFile -Encoding UTF8)) {
        $trimmed = $line.Trim()
        if (-not $trimmed -or $trimmed.StartsWith('#')) { continue }
        $idx = $trimmed.IndexOf('=')
        if ($idx -gt 0) {
            $localProps[$trimmed.Substring(0, $idx).Trim()] = $trimmed.Substring($idx + 1).Trim()
        }
    }
}
$keystore = if ($env:TV_KEYSTORE) { $env:TV_KEYSTORE.Trim() } elseif ($localProps.ContainsKey('tv.keystore')) { $localProps['tv.keystore'] } else { Join-Path $env:USERPROFILE '.android/debug.keystore' }
$keyAlias = if ($env:TV_KEY_ALIAS) { $env:TV_KEY_ALIAS.Trim() } elseif ($localProps.ContainsKey('tv.key.alias')) { $localProps['tv.key.alias'] } else { 'androiddebugkey' }
$storePass = if ($env:TV_STORE_PASS) { $env:TV_STORE_PASS } elseif ($localProps.ContainsKey('tv.store.pass')) { $localProps['tv.store.pass'] } else { 'android' }
$keyPass = if ($env:TV_KEY_PASS) { $env:TV_KEY_PASS } elseif ($localProps.ContainsKey('tv.key.pass')) { $localProps['tv.key.pass'] } else { $storePass }
if (-not (Test-Path -LiteralPath $keystore)) {
    throw "Keystore not found: $keystore"
}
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
    $prevAlias = $env:TV_KEY_ALIAS
    $prevStorePass = $env:TV_STORE_PASS
    $prevKeyPass = $env:TV_KEY_PASS
    try {
        $env:TV_KEY_ALIAS = $keyAlias
        $env:TV_STORE_PASS = $storePass
        $env:TV_KEY_PASS = $keyPass
        & java $signer $targetApk $code $ver $keystore "$manifestOut.next" $pkg
        if ($LASTEXITCODE -ne 0) { throw "Signing manifest failed for $Channel" }
    } finally {
        $env:TV_KEY_ALIAS = $prevAlias
        $env:TV_STORE_PASS = $prevStorePass
        $env:TV_KEY_PASS = $prevKeyPass
    }
    Move-Item -LiteralPath "$manifestOut.next" -Destination $manifestOut -Force
    Write-Host "Published $Channel ($pkg) v$ver ($code) -> $outDir"
}

Publish-Channel -ApkPath (Join-Path $root 'build/family-tv.apk') -Channel 'family-tv'
Publish-Channel -ApkPath (Join-Path $root 'build/family-tv-phone.apk') -Channel 'family-tv-phone'

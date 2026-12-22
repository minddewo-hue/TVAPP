param(
    [string]$Sdk = $env:ANDROID_HOME,
    [Alias('RelayCheckout')]
    [string]$TransferRoot = '',
    [string]$Channel = 'family-tv',
    [string]$Apk = '',
    [switch]$Deploy
)

$ErrorActionPreference = 'Stop'
if (-not $Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
if (-not $Sdk -and (Test-Path -LiteralPath 'D:\android_sdk')) { $Sdk = 'D:\android_sdk' }
if (-not $Sdk) { throw 'Set ANDROID_HOME or pass -Sdk.' }

$root = Split-Path -Parent $PSScriptRoot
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

if (-not $TransferRoot) {
    if ($env:TV_TRANSFER_DIR) {
        $TransferRoot = $env:TV_TRANSFER_DIR.Trim()
    } elseif ($localProps.ContainsKey('tv.transfer.dir')) {
        $TransferRoot = $localProps['tv.transfer.dir']
    } else {
        $TransferRoot = Join-Path $root 'server'
    }
}
if (-not [IO.Path]::IsPathRooted($TransferRoot)) {
    $TransferRoot = Join-Path $root $TransferRoot
}

$apkPath = if ($Apk) { $Apk } else { Join-Path $root 'build/family-tv.apk' }
if (-not (Test-Path -LiteralPath $apkPath)) {
    throw "APK not found: $apkPath"
}

$keystoreCfg = if ($env:TV_KEYSTORE) { $env:TV_KEYSTORE.Trim() } elseif ($localProps.ContainsKey('tv.keystore')) { $localProps['tv.keystore'] } else { '' }
$keystore = if ($keystoreCfg) {
    if ([IO.Path]::IsPathRooted($keystoreCfg)) { $keystoreCfg } else { Join-Path $root $keystoreCfg }
} else {
    Join-Path $env:USERPROFILE '.android/debug.keystore'
}
if (-not (Test-Path -LiteralPath $keystore)) {
    throw "Keystore not found: $keystore (configure tv.keystore in local.properties or TV_KEYSTORE)"
}
$keystoreAlias = if ($env:TV_KEY_ALIAS) { $env:TV_KEY_ALIAS.Trim() } elseif ($localProps.ContainsKey('tv.key.alias')) { $localProps['tv.key.alias'] } else { 'androiddebugkey' }
$storePass = if ($env:TV_STORE_PASS) { $env:TV_STORE_PASS } elseif ($localProps.ContainsKey('tv.store.pass')) { $localProps['tv.store.pass'] } else { '' }
if (-not $storePass) {
    if ($keystoreAlias -eq 'androiddebugkey') {
        $storePass = 'android'
    } else {
        throw 'Set tv.store.pass in local.properties or TV_STORE_PASS in environment.'
    }
}
$keyPass = if ($env:TV_KEY_PASS) { $env:TV_KEY_PASS } elseif ($localProps.ContainsKey('tv.key.pass')) { $localProps['tv.key.pass'] } else { $storePass }

$aapt2 = Join-Path $Sdk 'build-tools/35.0.0/aapt2.exe'
$badging = (& $aapt2 dump badging $apkPath) -join "`n"
if ($LASTEXITCODE -ne 0 -or $badging -notmatch "package: name='([^']+)' versionCode='([0-9]+)' versionName='([0-9]+(?:\.[0-9]+){1,3}(?:-[A-Za-z0-9.]+)?)'") {
    throw "Could not read APK package/version metadata from $apkPath"
}
$pkg = $Matches[1]
$code = $Matches[2]
$version = $Matches[3]
$name = "$Channel-$code.apk"

$localDir = Join-Path $TransferRoot "updates/$Channel"
New-Item -ItemType Directory -Force -Path $localDir | Out-Null
$artifact = Join-Path $localDir $name
$manifest = Join-Path $localDir 'version.json'
$hash = (Get-FileHash -LiteralPath $apkPath -Algorithm SHA256).Hash
if ((Test-Path -LiteralPath $artifact) -and (Get-FileHash -LiteralPath $artifact -Algorithm SHA256).Hash -ne $hash) {
    throw 'This versionCode already exists with different bytes. Increase the versionCode before publishing.'
}

$signer = Join-Path $PSScriptRoot 'SignUpdateManifest.java'
$prevStorePass = $env:TV_STORE_PASS
$prevKeyPass = $env:TV_KEY_PASS
try {
    $env:TV_STORE_PASS = $storePass
    $env:TV_KEY_PASS = $keyPass
    & java $signer --apk $apkPath --code $code --name $version `
        --keystore $keystore --alias $keystoreAlias --package $pkg --out "$manifest.next"
    if ($LASTEXITCODE -ne 0) { throw 'Could not sign update manifest.' }
} finally {
    $env:TV_STORE_PASS = $prevStorePass
    $env:TV_KEY_PASS = $prevKeyPass
}

if (!(Test-Path -LiteralPath $artifact)) {
    Copy-Item -LiteralPath $apkPath -Destination $artifact
}
Move-Item -LiteralPath "$manifest.next" -Destination $manifest -Force
if (!$Deploy) {
    Write-Output "Staged $Channel ($pkg) $version ($code) -> $localDir"
    return
}

$relayUser = if ($env:TV_RELAY_USER) { $env:TV_RELAY_USER.Trim() } elseif ($localProps.ContainsKey('tv.relay.user')) { $localProps['tv.relay.user'] } else { '' }
$relayHost = if ($env:TV_RELAY_HOST) { $env:TV_RELAY_HOST.Trim() } elseif ($localProps.ContainsKey('tv.relay.host')) { $localProps['tv.relay.host'] } else { '' }
if (-not $relayUser -or -not $relayHost) {
    throw 'Set tv.relay.user and tv.relay.host in local.properties before using -Deploy.'
}
$relayBaseDir = if ($env:TV_RELAY_REMOTE_DIR) { $env:TV_RELAY_REMOTE_DIR.Trim() } elseif ($localProps.ContainsKey('tv.relay.dir')) { $localProps['tv.relay.dir'] } else { '/home/analyzer/work_space/rhzycode-transfer' }
$sshTarget = "${relayUser}@${relayHost}"
$remote = ($relayBaseDir.TrimEnd('/')) + "/updates/$Channel"
$stage = "$remote/.incoming-$([guid]::NewGuid().ToString('N'))"
& ssh -o BatchMode=yes $sshTarget "umask 022 && mkdir -p '$remote' && mkdir '$stage'"
if ($LASTEXITCODE -ne 0) { throw 'Could not prepare remote update directory.' }
& scp -o BatchMode=yes $artifact $manifest "${sshTarget}:$stage/"
if ($LASTEXITCODE -ne 0) { throw 'Could not transfer release files.' }
$deployCommand = "set -e; cd '$remote'; chmod 0644 '$stage/$name' '$stage/version.json'; " +
    "if test -e '$name'; then cmp -s '$stage/$name' '$name'; else ln '$stage/$name' '$name'; fi; " +
    "mv -f '$stage/version.json' version.json; rm '$stage/$name'; rmdir '$stage'"
& ssh -o BatchMode=yes $sshTarget $deployCommand
if ($LASTEXITCODE -ne 0) { throw 'Could not publish release. Existing versioned artifacts are immutable.' }
Write-Output "Published Family TV $version ($code)"

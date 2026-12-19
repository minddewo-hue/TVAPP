param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$RelayCheckout = 'D:\work_space\RHZYCODE\transferserver',
    [switch]$Deploy
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$apk = Join-Path $root 'build/family-tv.apk'
$keystore = Join-Path $root 'app-secrets/zerone-release.jks'
$keystorePassword = 'ebTzX9GQDBBRJTVopA2zfPV2KNpkhjUL'
$keystoreAlias = 'zerone-release'
$badging = (& (Join-Path $Sdk 'build-tools/35.0.0/aapt2.exe') dump badging $apk) -join "`n"
if ($LASTEXITCODE -ne 0 -or $badging -notmatch "package: name='com\.familytv\.player' versionCode='([0-9]+)' versionName='([0-9.]+)'") {
    throw 'Could not read TVAPP release version.'
}
$code = $Matches[1]
$version = $Matches[2]
$name = "family-tv-$code.apk"
$localDir = Join-Path $RelayCheckout 'updates/family-tv'
New-Item -ItemType Directory -Force -Path $localDir | Out-Null
$artifact = Join-Path $localDir $name
$manifest = Join-Path $localDir 'version.json'
$hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash
if ((Test-Path -LiteralPath $artifact) -and (Get-FileHash -LiteralPath $artifact).Hash -ne $hash) {
    throw 'This versionCode already exists with different bytes. Increase the versionCode before publishing.'
}
& java (Join-Path $PSScriptRoot 'SignUpdateManifest.java') $apk $code $version `
    $keystore $keystoreAlias $keystorePassword "$manifest.next" com.familytv.player
if ($LASTEXITCODE -ne 0) { throw 'Could not sign update manifest.' }
if (!(Test-Path -LiteralPath $artifact)) { Copy-Item -LiteralPath $apk -Destination $artifact }
Move-Item -LiteralPath "$manifest.next" -Destination $manifest -Force
if (!$Deploy) { return }

$localProps = @{}
$localPropsFile = Join-Path $root 'local.properties'
if (Test-Path -LiteralPath $localPropsFile) {
    foreach ($line in (Get-Content -LiteralPath $localPropsFile -Encoding UTF8)) {
        $trimmed = $line.Trim()
        if (-not $trimmed -or $trimmed.StartsWith('#')) { continue }
        $idx = $trimmed.IndexOf('=')
        if ($idx -gt 0) { $localProps[$trimmed.Substring(0, $idx).Trim()] = $trimmed.Substring($idx + 1).Trim() }
    }
}
$relayUser = if ($env:TV_RELAY_USER) { $env:TV_RELAY_USER.Trim() } elseif ($localProps.ContainsKey('tv.relay.user')) { $localProps['tv.relay.user'] } else { '' }
$relayHost = if ($env:TV_RELAY_HOST) { $env:TV_RELAY_HOST.Trim() } elseif ($localProps.ContainsKey('tv.relay.host')) { $localProps['tv.relay.host'] } else { '' }
if (-not $relayUser -or -not $relayHost) { throw 'Set tv.relay.user and tv.relay.host in local.properties before using -Deploy.' }
$sshTarget = "${relayUser}@${relayHost}"
$remote = '/home/analyzer/work_space/rhzycode-transfer/updates/family-tv'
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

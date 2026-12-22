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
if (-not $Sdk -and (Test-Path -LiteralPath 'D:\android_sdk')) { $Sdk = 'D:\android_sdk' }
if (-not $Sdk) { throw 'Set ANDROID_HOME or pass -Sdk.' }

function Invoke-Checked {
    param([string]$Tool, [string[]]$Arguments)
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Tool exited with code $LASTEXITCODE." }
}

$env:ANDROID_HOME = $Sdk
$env:ANDROID_SDK_ROOT = $Sdk

$sdkTools = Join-Path $Sdk "build-tools/$BuildTools"
$aapt2 = Join-Path $sdkTools 'aapt2.exe'
$apksigner = Join-Path $sdkTools 'apksigner.bat'
$androidDir = Join-Path $PSScriptRoot 'android'
$gradlew = Join-Path $androidDir 'gradlew.bat'
$buildDir = Join-Path $PSScriptRoot 'build'
New-Item -ItemType Directory -Force -Path $buildDir | Out-Null

# Load local-only deployment properties (gitignored local.properties) without printing secrets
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

$customKeystore = if ($env:TV_KEYSTORE) { $env:TV_KEYSTORE.Trim() } elseif ($localProps.ContainsKey('tv.keystore')) { $localProps['tv.keystore'] } else { '' }
if ($customKeystore) {
    $resolvedKs = if ([IO.Path]::IsPathRooted($customKeystore)) { $customKeystore } else { Join-Path $PSScriptRoot $customKeystore }
    if (-not (Test-Path -LiteralPath $resolvedKs)) {
        throw "Configured release keystore not found: $resolvedKs"
    }
} else {
    $androidUser = Join-Path $env:USERPROFILE '.android'
    $debugKeystore = Join-Path $androidUser 'debug.keystore'
    if (-not (Test-Path -LiteralPath $debugKeystore)) {
        New-Item -ItemType Directory -Force -Path $androidUser | Out-Null
        Invoke-Checked 'keytool' @('-genkeypair', '-keystore', $debugKeystore, '-storepass', 'android',
            '-alias', 'androiddebugkey', '-keypass', 'android', '-dname', 'CN=Android Debug,O=Android,C=US',
            '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000')
    }
}

$flavor = 'tv'
$buildType = 'release'
$gradleTask = ':app:assembleTvRelease'
$targetApk = Join-Path $buildDir 'family-tv.apk'
$mustNotHaveHome = $false

if ($Isolated) {
    $flavor = 'preview'
    $buildType = 'debug'
    $gradleTask = ':app:assemblePreviewDebug'
    $targetApk = Join-Path $buildDir 'family-tv-preview.apk'
    $mustNotHaveHome = $true
} elseif ($PhoneTest) {
    $flavor = 'phone'
    $buildType = 'debug'
    $gradleTask = ':app:assemblePhoneDebug'
    $targetApk = Join-Path $buildDir 'family-tv-phone.apk'
    $mustNotHaveHome = $true
} elseif ($TestBuild) {
    $flavor = 'tvTest'
    $buildType = 'debug'
    $gradleTask = ':app:assembleTvTestDebug'
    $targetApk = Join-Path $buildDir 'family-tv-test.apk'
    $mustNotHaveHome = $false
}

$gradleArgs = @($gradleTask, '--console=plain')
if ($UpdateTestVersion -gt 0) {
    if (-not $Isolated -and -not $PhoneTest -and -not $TestBuild) {
        $targetApk = Join-Path $buildDir 'family-tv-update-test.apk'
    }
    $gradleArgs += "-PversionCodeOverride=$UpdateTestVersion"
}

Push-Location $androidDir
try {
    & $gradlew @gradleArgs | Out-Host
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle build ($gradleTask) failed with exit code $LASTEXITCODE."
    }
} finally {
    Pop-Location
}

$apkOutputDir = Join-Path $androidDir "app/build/outputs/apk/$flavor/$buildType"
$builtApks = @(Get-ChildItem -LiteralPath $apkOutputDir -Filter '*.apk' -File -ErrorAction Stop |
    Where-Object { $_.Name -notlike '*-unsigned.apk' })
if ($builtApks.Count -eq 0) {
    throw "No signed APK produced in $apkOutputDir"
}
$builtApk = ($builtApks | Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName

# Verify APK signature
& $apksigner verify $builtApk | Out-Host
if ($LASTEXITCODE -ne 0) {
    throw "APK signature verification failed for $builtApk"
}

# Verify merged AndroidManifest HOME launcher safety
$xmlTree = (& $aapt2 dump xmltree $builtApk --file AndroidManifest.xml) -join "`n"
if ($LASTEXITCODE -ne 0) {
    throw "Could not inspect AndroidManifest.xml in $builtApk"
}
$hasHomeCategory = $xmlTree -match 'android\.intent\.category\.HOME"'
if ($mustNotHaveHome -and $hasHomeCategory) {
    throw "SAFETY VIOLATION: $flavor APK ($builtApk) contains android.intent.category.HOME!"
}
if (-not $mustNotHaveHome -and -not $hasHomeCategory) {
    throw "Expected TV launcher HOME category in $flavor APK ($builtApk), but it was missing."
}

Copy-Item -LiteralPath $builtApk -Destination $targetApk -Force
Write-Output $targetApk

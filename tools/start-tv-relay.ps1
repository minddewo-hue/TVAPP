param(
  [string]$RelayHost = "",
  [string]$RelayUser = "",
  [int]$LocalPort = 8787,
  [int]$RemotePort = 8787,
  [switch]$NoLocalServer
)

$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $PSScriptRoot
$ServerDir = Join-Path $RootDir "server"
$LogDir = Join-Path $ServerDir "logs"
if (!(Test-Path $LogDir)) {
  New-Item -ItemType Directory -Path $LogDir -Force | Out-Null
}
$TunnelLog = Join-Path $LogDir "tunnel.log"

$localProps = @{}
$localPropsFile = Join-Path $RootDir "local.properties"
if (Test-Path -LiteralPath $localPropsFile) {
  foreach ($line in (Get-Content -LiteralPath $localPropsFile -Encoding UTF8)) {
    $trimmed = $line.Trim()
    if (-not $trimmed -or $trimmed.StartsWith("#")) { continue }
    $idx = $trimmed.IndexOf("=")
    if ($idx -gt 0) {
      $localProps[$trimmed.Substring(0, $idx).Trim()] = $trimmed.Substring($idx + 1).Trim()
    }
  }
}

if (-not $RelayHost) {
  if ($env:TV_RELAY_HOST) { $RelayHost = $env:TV_RELAY_HOST.Trim() }
  elseif ($localProps.ContainsKey("tv.relay.host")) { $RelayHost = $localProps["tv.relay.host"] }
}
if (-not $RelayUser) {
  if ($env:TV_RELAY_USER) { $RelayUser = $env:TV_RELAY_USER.Trim() }
  elseif ($localProps.ContainsKey("tv.relay.user")) { $RelayUser = $localProps["tv.relay.user"] }
}
if (-not $RelayHost -or -not $RelayUser) {
  throw "Set tv.relay.host and tv.relay.user in local.properties (see local.properties.example) or pass -RelayHost and -RelayUser."
}

function Write-TunnelLog {
  param([string]$Message)
  $line = "[{0}] {1}" -f (Get-Date -Format "yyyy-MM-dd HH:mm:ss"), $Message
  Write-Host $line
  Add-Content -Path $TunnelLog -Value $line -Encoding UTF8
}

function Test-LocalPortOpen {
  param([int]$Port)
  try {
    $client = New-Object System.Net.Sockets.TcpClient
    $async = $client.BeginConnect("127.0.0.1", $Port, $null, $null)
    $connected = $async.AsyncWaitHandle.WaitOne(500, $false)
    if ($connected -and $client.Connected) {
      $client.EndConnect($async)
      $client.Close()
      return $true
    }
    $client.Close()
    return $false
  } catch {
    return $false
  }
}

if (-not $NoLocalServer) {
  if (Test-LocalPortOpen -Port $LocalPort) {
    Write-TunnelLog "Local TVapp server is already listening on 127.0.0.1:$LocalPort"
  } else {
    Write-TunnelLog "Starting local TVapp server on port $LocalPort..."
    $outLog = Join-Path $LogDir "server-out.log"
    $errLog = Join-Path $LogDir "server-err.log"
    $proc = Start-Process -FilePath "node" `
      -ArgumentList "server.js" `
      -WorkingDirectory $ServerDir `
      -RedirectStandardOutput $outLog `
      -RedirectStandardError $errLog `
      -WindowStyle Hidden `
      -PassThru
    $ready = $false
    for ($i = 0; $i -lt 30; $i++) {
      Start-Sleep -Milliseconds 300
      if (Test-LocalPortOpen -Port $LocalPort) {
        $ready = $true
        break
      }
    }
    if ($ready) {
      Write-TunnelLog "Local TVapp server started (PID=$($proc.Id))."
    } else {
      Write-TunnelLog "WARNING: Local TVapp server (PID=$($proc.Id)) not yet responding on 127.0.0.1:$LocalPort; check $errLog"
    }
  }
}

Write-TunnelLog "Starting SSH reverse tunnel: ${RelayUser}@${RelayHost} 127.0.0.1:${RemotePort} -> local 127.0.0.1:${LocalPort}"

while ($true) {
  Write-TunnelLog "Connecting reverse tunnel..."
  $sshArgs = @(
    "-N",
    "-o", "BatchMode=yes",
    "-o", "ExitOnForwardFailure=yes",
    "-o", "ServerAliveInterval=15",
    "-o", "ServerAliveCountMax=3",
    "-o", "TCPKeepAlive=yes",
    "-o", "StrictHostKeyChecking=no",
    "-R", "127.0.0.1:${RemotePort}:127.0.0.1:${LocalPort}",
    "${RelayUser}@${RelayHost}"
  )
  & ssh @sshArgs
  $code = $LASTEXITCODE
  Write-TunnelLog "Reverse tunnel exited (code=$code). Reconnecting in 3s..."
  Start-Sleep -Seconds 3
}

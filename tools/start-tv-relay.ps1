param(
  [string]$RelayHost = "",
  [string]$RelayUser = "",
  [int]$LocalPort = 8787,
  [int]$RemotePort = 8787,
  [switch]$NoLocalServer,
  [switch]$LanMode
)

$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $PSScriptRoot
$ServerDir = Join-Path $RootDir "server"
$LogDir = Join-Path $ServerDir "logs"
if (!(Test-Path $LogDir)) {
  New-Item -ItemType Directory -Path $LogDir -Force | Out-Null
}
$TunnelLog = Join-Path $LogDir "tunnel.log"
$OutLog = Join-Path $LogDir "server-out.log"
$ErrLog = Join-Path $LogDir "server-err.log"
$MaxLogBytes = 10 * 1024 * 1024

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

function Rotate-LogIfNeeded {
  param([string]$FilePath)
  try {
    if (Test-Path -LiteralPath $FilePath) {
      $item = Get-Item -LiteralPath $FilePath
      if ($item.Length -gt $MaxLogBytes) {
        Move-Item -LiteralPath $FilePath -Destination "$FilePath.1" -Force
      }
    }
  } catch {
    # Log file may currently be held open by a running process; rotate on next restart.
  }
}

function Write-TunnelLog {
  param([string]$Message)
  Rotate-LogIfNeeded -FilePath $TunnelLog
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

$script:ServerProc = $null

function Ensure-LocalServer {
  if ($NoLocalServer) { return }
  if ($script:ServerProc -and -not $script:ServerProc.HasExited) {
    return
  }
  if (Test-LocalPortOpen -Port $LocalPort) {
    if (-not $script:ExternalServerNoted) {
      Write-TunnelLog "Local TVapp server is already listening on 127.0.0.1:$LocalPort"
      $script:ExternalServerNoted = $true
    }
    return
  }
  $script:ExternalServerNoted = $false
  Rotate-LogIfNeeded -FilePath $OutLog
  Rotate-LogIfNeeded -FilePath $ErrLog

  if (-not $LanMode) {
    $env:PUBLIC_MODE = "1"
  }
  $env:PORT = "$LocalPort"

  Write-TunnelLog "Starting local TVapp server on port $LocalPort (PUBLIC_MODE=$($env:PUBLIC_MODE))..."
  $script:ServerProc = Start-Process -FilePath "node" `
    -ArgumentList "server.js" `
    -WorkingDirectory $ServerDir `
    -RedirectStandardOutput $OutLog `
    -RedirectStandardError $ErrLog `
    -WindowStyle Hidden `
    -PassThru

  $ready = $false
  for ($i = 0; $i -lt 30; $i++) {
    Start-Sleep -Milliseconds 300
    if ($script:ServerProc.HasExited) { break }
    if (Test-LocalPortOpen -Port $LocalPort) {
      $ready = $true
      break
    }
  }
  if ($ready) {
    Write-TunnelLog "Local TVapp server started (PID=$($script:ServerProc.Id))."
  } else {
    Write-TunnelLog "WARNING: Local TVapp server (PID=$($script:ServerProc.Id)) not yet responding on 127.0.0.1:$LocalPort; check $ErrLog"
  }
}

Ensure-LocalServer

Write-TunnelLog "Starting SSH reverse tunnel: ${RelayUser}@${RelayHost} 127.0.0.1:${RemotePort} -> local 127.0.0.1:${LocalPort}"

$sshProc = $null
try {
  while ($true) {
    Ensure-LocalServer
    Write-TunnelLog "Connecting reverse tunnel..."
    $sshArgs = @(
      "-N",
      "-o", "BatchMode=yes",
      "-o", "ExitOnForwardFailure=yes",
      "-o", "ServerAliveInterval=15",
      "-o", "ServerAliveCountMax=3",
      "-o", "TCPKeepAlive=yes",
      "-o", "StrictHostKeyChecking=accept-new",
      "-R", "127.0.0.1:${RemotePort}:127.0.0.1:${LocalPort}",
      "${RelayUser}@${RelayHost}"
    )
    $sshProc = Start-Process -FilePath "ssh" -ArgumentList $sshArgs -NoNewWindow -PassThru
    while (-not $sshProc.HasExited) {
      Start-Sleep -Seconds 2
      Ensure-LocalServer
    }
    $code = $sshProc.ExitCode
    Write-TunnelLog "Reverse tunnel exited (code=$code). Reconnecting in 3s..."
    Start-Sleep -Seconds 3
  }
} finally {
  if ($sshProc -and -not $sshProc.HasExited) {
    try { Stop-Process -Id $sshProc.Id -Force } catch {}
  }
}

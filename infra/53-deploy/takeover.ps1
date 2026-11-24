# takeover.ps1 -- WorkTool .53 takeover: two one-time authorizations, then the session
# can deploy / read logs / restart .53 and drive the phone by itself.
#
# Usage (Windows PowerShell 5.1 or PowerShell 7+):
#   cd C:\Users\ivans\PycharmProjects\WorkTool
#   powershell -ExecutionPolicy Bypass -File infra\53-deploy\takeover.ps1
#
# Deliberately ASCII-only in code and messages: Windows PowerShell 5.1 decodes a
# BOM-less UTF-8 script as the system ANSI code page, and non-ASCII text corrupts
# string parsing. Parameters exist for sandbox acceptance tests; defaults = production.
param(
  [string]$Root = 'C:\Users\ivans\PycharmProjects\WorkTool',
  [string]$SshTarget = 'friend@192.168.5.53',
  [string]$UserProfile = $env:USERPROFILE
)
$ErrorActionPreference = 'Continue'
Set-Location -LiteralPath $Root

# (1) adb: copy the HOST adbkey (the key the phone already trusts) into the repo's
#     git-ignored private folder. Every sandbox session generates its own adb key, which
#     the phone treats as a different computer, hence "unauthorized" until this is done.
$androidDir = [IO.Path]::Combine($Root, 'local-private', 'keys', 'android')
New-Item -ItemType Directory -Force -Path $androidDir | Out-Null
$src = [IO.Path]::Combine($UserProfile, '.android')
$adbOk = $false
foreach ($f in @('adbkey', 'adbkey.pub')) {
  $p = [IO.Path]::Combine($src, $f)
  if (Test-Path -LiteralPath $p) {
    Copy-Item -LiteralPath $p -Destination ([IO.Path]::Combine($androidDir, $f)) -Force
    if ($f -eq 'adbkey') { $adbOk = $true }
  }
}
if ($adbOk) {
  Write-Host '[adb] OK    host adbkey copied to local-private\keys\android'
} else {
  Write-Host "[adb] WARN  $src\adbkey not found (USB debugging never enabled on this PC?)"
  Write-Host '[adb]       If the phone shows an Allow USB debugging prompt later, tick Always allow.'
}

# (2) SSH: authorize the session public key on .53 (once). The private key stays in
#     local-private\keys\ssh\wt_53 (git-ignored) and is shared by sandbox sessions.
$pubPath = [IO.Path]::Combine($Root, 'local-private', 'keys', 'ssh', 'wt_53.pub')
if (-not (Test-Path -LiteralPath $pubPath)) {
  Write-Host "[ssh] ERROR  missing $pubPath"
  exit 1
}
$key = (Get-Content -LiteralPath $pubPath -Raw).Trim()
if ($key -notmatch '^ssh-ed25519 AAAA[0-9A-Za-z+/=]+ ') {
  Write-Host "[ssh] ERROR  unexpected public key format: $key"
  exit 1
}
# Remote command is bash with ';' and if/else only. The key is single-quoted on the
# remote side ('' inside a PowerShell single-quoted string): PowerShell 5.1 does not
# escape embedded double quotes when passing arguments to native executables.
$remote = 'mkdir -p ~/.ssh; chmod 700 ~/.ssh; touch ~/.ssh/authorized_keys; chmod 600 ~/.ssh/authorized_keys; if grep -qF ''__KEY__'' ~/.ssh/authorized_keys; then echo SSH-ALREADY; else echo ''__KEY__'' >> ~/.ssh/authorized_keys; echo SSH-AUTH-OK; fi'
$remote = $remote.Replace('__KEY__', $key)
Write-Host "[ssh] authorizing the session key on $SshTarget (you may be asked for a password once)..."
ssh -o StrictHostKeyChecking=accept-new $SshTarget $remote
if ($LASTEXITCODE -eq 0) {
  Write-Host '[ssh] DONE. Tell the session: keys ready.'
} else {
  Write-Host "[ssh] FAILED (exit $LASTEXITCODE). Make sure 'ssh $SshTarget' works from this PC, then re-run."
}

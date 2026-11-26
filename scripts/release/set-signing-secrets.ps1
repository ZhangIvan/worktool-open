# set-signing-secrets.ps1 - Push the four Android release-signing secrets to GitHub Actions.
#
# The keystore and its password never appear on a command line, never touch a temporary
# file and are never printed: each value is written as raw bytes into the GitHub CLI
# process through its standard input. Only secret NAMES are printed.
#
# Usage (from anywhere):
#   powershell -ExecutionPolicy Bypass -File scripts\release\set-signing-secrets.ps1 [-Repo owner/name] [-RepoRoot path]
#
# Requires: GitHub CLI (gh) installed and logged in (gh auth login).
# Reads (never printed, never copied out of the repo):
#   secrets\worktool-open.jks      release keystore
#   secrets\keystore-pass.txt      its password (store and key share it)
# Writes: GitHub Actions secrets WORKTOOL_KEYSTORE_B64, WORKTOOL_STORE_PASSWORD,
#         WORKTOOL_KEY_ALIAS, WORKTOOL_KEY_PASSWORD (the four android.yml reads).
#
# Written for Windows PowerShell 5.1 (ASCII only, CRLF, no nested double quotes).
# Do NOT switch back to Start-Process -RedirectStandardInput: it reads the file as text
# and appends a newline, which silently corrupts the password secret.
param(
    [string]$Repo = "",
    [string]$RepoRoot = ""
)
$ErrorActionPreference = "Stop"
$root = $RepoRoot
if ($root -eq "") {
    # scripts\release -> scripts -> repo root
    $root = (Split-Path -Parent $PSScriptRoot)
    $root = (Split-Path -Parent $root)
}
# Path.Combine keeps this runnable on both Windows and Linux (the self-test runs on Linux).
$ks = [IO.Path]::Combine($root, "secrets", "worktool-open.jks")
$pw = [IO.Path]::Combine($root, "secrets", "keystore-pass.txt")
$alias = "worktool-open"

if (-not (Test-Path $ks)) { Write-Host "keystore not found: $ks"; exit 2 }
if (-not (Test-Path $pw)) { Write-Host "password file not found: $pw"; exit 2 }
$gh = Get-Command gh -ErrorAction SilentlyContinue
if ($gh -eq $null) { Write-Host "GitHub CLI (gh) not found. Install it, run: gh auth login"; exit 2 }
if (($Repo -ne "") -and ($Repo -notmatch "^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")) {
    Write-Host "Repo must look like owner/name, got: $Repo"
    exit 2
}

$b64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes($ks))
$pass = ([IO.File]::ReadAllText($pw)).Trim()
if ($pass.Length -lt 8) { Write-Host "password file looks wrong (too short): $pw"; exit 2 }
$utf8 = New-Object System.Text.UTF8Encoding($false)
$items = @(
    @{ Name = "WORKTOOL_KEYSTORE_B64"; Value = $b64 },
    @{ Name = "WORKTOOL_STORE_PASSWORD"; Value = $pass },
    @{ Name = "WORKTOOL_KEY_ALIAS"; Value = $alias },
    @{ Name = "WORKTOOL_KEY_PASSWORD"; Value = $pass }
)
foreach ($it in $items) {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $gh.Source
    if ($Repo -eq "") { $psi.Arguments = "secret set " + $it.Name }
    else { $psi.Arguments = "secret set " + $it.Name + " --repo " + $Repo }
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardInput = $true
    $proc = [System.Diagnostics.Process]::Start($psi)
    $bytes = $utf8.GetBytes($it.Value)
    $proc.StandardInput.BaseStream.Write($bytes, 0, $bytes.Length)
    $proc.StandardInput.BaseStream.Flush()
    $proc.StandardInput.Close()
    $proc.WaitForExit()
    if ($proc.ExitCode -ne 0) {
        Write-Host ("gh secret set failed for " + $it.Name + " (exit " + $proc.ExitCode + ")")
        exit 1
    }
    Write-Host ("set " + $it.Name)
}
Write-Host "done: 4 secrets set. The next CI run builds a signed release APK (see docs/ops/SIGNING.md)."

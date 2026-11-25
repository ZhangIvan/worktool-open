<#
.SYNOPSIS
  WorkTool-Open ephemeral acceptance server -- REMOTE half. Runs ON the Docker host
  (Windows, Docker Desktop, Linux containers). Driven by infra/ephemeral/ephemeral-server.sh.

.ZERO-RESIDENCE PROTOCOL (the host is shared; nothing may be left behind):
  * Every object this script creates carries ONE prefix, passed in -Prefix:
      image       <prefix>/server:<revision>     docker import of a prebuilt rootfs tar:
                                                 no docker build => no build-cache residue
      container   <prefix>-server
      volume      <prefix>-data
      staging dir %USERPROFILE%\<prefix>-stage    rootfs.tar, wt.env, this script
  * It never prunes, never touches objects without the prefix, never changes Docker or
    Windows settings, never pulls base images (works offline).
  *   OPTIONAL, opt-in, off by default: -OpenPortFor <ip,cidr,...> adds ONE Windows Firewall
    inbound rule named <prefix>-acceptance-<port> (tcp/<port>, Private+Domain profiles, restricted
    to the given remote addresses). Needed because Windows blocks inbound connections to
    Docker Desktop's published ports by default. Cleanup removes it; it requires an elevated session.
  * -Action Cleanup removes exactly those objects. Run -Action Baseline before and after
    and diff the output (the local half does that and fails on any prefix residue).
#>
param(
  [Parameter(Mandatory = $true)]
  [ValidateSet('Baseline', 'Import', 'Issue', 'Run', 'Status', 'Cleanup')]
  [string]$Action,

  [Parameter(Mandatory = $true)]
  [ValidatePattern('^wt-[a-z0-9][a-z0-9-]{1,40}$')]
  [string]$Prefix,

  [ValidatePattern('^[A-Za-z0-9._-]{1,64}$')]
  [string]$Revision = 'local',

  [int]$Port = 8463,

  [string]$Stage = '',

  [string]$Device = '',

  [string]$OpenPortFor = ''
)

$ErrorActionPreference = 'Continue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

if ([string]::IsNullOrEmpty($Stage)) { $Stage = Join-Path $env:USERPROFILE ($Prefix + '-stage') }
$Image = "$Prefix/server:$Revision"
$Container = "$Prefix-server"
$Volume = "$Prefix-data"
$EnvFile = Join-Path $Stage 'wt.env'

# Explicit flags (no reliance on env defaults): the database MUST live on the mounted volume
# (/data is the only writable path for uid 65534; WORKDIR /app is root-owned and read-only).
# Secrets and the callback receiver come from wt.env: WT_CALLBACK_URL, WT_CALLBACK_SECRET.
$ServerArgs = @('-listen', '0.0.0.0:8463',
  '-tls-cert', '/app/certs/server.crt', '-tls-key', '/app/certs/server.key',
  '-db', '/data/worktool.db',
  '-admin-ui', '/app/admin', '-enable-query-retention')
if (-not [string]::IsNullOrEmpty($Device)) { $ServerArgs += @('-query-503-global-device', $Device) }

function Write-Section([string]$Title) { Write-Output ('## ' + $Title) }

function Get-PrefixHits {
  $hits = @()
  $hits += @(docker ps -a --format '{{.Names}} {{.Image}}' | Select-String -SimpleMatch $Prefix | ForEach-Object { 'container: ' + $_.Line })
  $hits += @(docker images --format '{{.Repository}}:{{.Tag}}' | Select-String -SimpleMatch $Prefix | ForEach-Object { 'image: ' + $_.Line })
  $hits += @(docker volume ls --format '{{.Name}}' | Select-String -SimpleMatch $Prefix | ForEach-Object { 'volume: ' + $_.Line })
  $hits += @(docker network ls --format '{{.Name}}' | Select-String -SimpleMatch $Prefix | ForEach-Object { 'network: ' + $_.Line })
  $hits += @(Get-PrefixedFirewallRules | ForEach-Object { 'firewall: ' + $_.DisplayName })
  if ($hits.Count -eq 0) { Write-Output 'none' } else { $hits }
}

function Get-PrefixedFirewallRules {
  if (Get-Command Get-NetFirewallRule -ErrorAction SilentlyContinue) {
    Get-NetFirewallRule -ErrorAction SilentlyContinue | Where-Object { $_.DisplayName -like ($Prefix + '-*') }
  }
}

function Ensure-FirewallRule {
  if ([string]::IsNullOrEmpty($OpenPortFor)) { return }
  $ruleName = "$Prefix-acceptance-$Port"
  $existing = @(Get-NetFirewallRule -DisplayName $ruleName -ErrorAction SilentlyContinue)
  if ($existing.Count -gt 0) { Write-Output "firewall rule exists: $ruleName"; return }
  try {
    New-NetFirewallRule -DisplayName $ruleName -Description 'Temporary: WorkTool-Open ephemeral acceptance server. Removed by infra/ephemeral cleanup.' `
      -Direction Inbound -Action Allow -Protocol TCP -LocalPort $Port -Profile Private,Domain `
      -RemoteAddress $OpenPortFor.Split(',') | Out-Null
  } catch { throw "could not add firewall rule '$ruleName' (needs an elevated session): $($_.Exception.Message)" }
  Write-Output "firewall rule added: $ruleName (tcp/$Port inbound from $OpenPortFor, Private+Domain)"
}

function Invoke-Baseline {
  Write-Section 'docker-version'
  docker version --format 'client={{.Client.Version}} server={{.Server.Version}} {{.Server.Os}}/{{.Server.Arch}}'
  Write-Section 'containers'
  docker ps -a --no-trunc --format '{{.ID}}|{{.Image}}|{{.Names}}|{{.Status}}|{{.Ports}}'
  Write-Section 'images'
  docker images --no-trunc --format '{{.ID}}|{{.Repository}}:{{.Tag}}|{{.Size}}'
  Write-Section 'volumes'
  docker volume ls --format '{{.Name}}|{{.Driver}}'
  Write-Section 'networks'
  docker network ls --format '{{.ID}}|{{.Name}}|{{.Driver}}'
  Write-Section 'builders'
  docker buildx ls
  Write-Section 'prefix-hits'
  Get-PrefixHits
  Write-Section 'stage-dir-exists'
  Write-Output (Test-Path $Stage)
  Write-Section 'firewall-rules-with-prefix'
  $rules = @(Get-PrefixedFirewallRules | ForEach-Object { $_.DisplayName })
  if ($rules.Count -eq 0) { Write-Output 'none' } else { $rules }
}

function Import-Image {
  $tar = Join-Path $Stage 'rootfs.tar'
  if (-not (Test-Path $tar)) { throw "missing $tar" }
  $existing = @(docker images --format '{{.Repository}}:{{.Tag}}' | Where-Object { $_ -eq $Image })
  if ($existing.Count -gt 0) { Write-Output "IMPORT skipped, image exists: $Image"; return }
  # docker import --change: the ONLY way metadata is set. The backslash-escaped quotes are the
  # Windows PowerShell 5.1 way to pass a literal double quote to a native executable; the result is
  # verified below (exec-form ENTRYPOINT or we fail).
  docker import --change 'WORKDIR /app' --change 'USER 65534:65534' --change 'EXPOSE 8463/tcp' --change 'ENTRYPOINT [\"/app/worktool-open-server\"]' $tar $Image | Out-Null
  if ($LASTEXITCODE -ne 0) { throw "docker import failed with exit code $LASTEXITCODE" }
  $entry = docker image inspect --format '{{json .Config.Entrypoint}}' $Image
  $user = docker image inspect --format '{{.Config.User}}' $Image
  if ($entry -ne '["/app/worktool-open-server"]' -or $user -ne '65534:65534') {
    docker image rm $Image | Out-Null
    throw "imported image metadata is wrong (entrypoint=$entry user=$user); image removed"
  }
  Write-Output "IMPORT ok: $Image entrypoint=$entry user=$user"
}

function Invoke-IssueTokens {
  if (-not (Test-Path $EnvFile)) { throw "missing $EnvFile" }
  $volumes = @(docker volume ls --format '{{.Name}}' | Where-Object { $_ -eq $Volume })
  if ($volumes.Count -eq 0) { docker volume create $Volume | Out-Null }
  # One-shot containers (--rm): the server inserts the token hash into /data/worktool.db and exits.
  $admin = @(docker run --rm --env-file $EnvFile -v "${Volume}:/data" $Image ($ServerArgs + @('-issue-admin-token')) | Where-Object { $_ -like 'ADMIN_TOKEN=*' })
  if ($admin.Count -eq 0) { throw 'admin token was not issued (see stderr above)' }
  $approver = @(docker run --rm --env-file $EnvFile -v "${Volume}:/data" $Image ($ServerArgs + @('-issue-approver-token')) | Where-Object { $_ -like 'APPROVER_TOKEN=*' })
  if ($approver.Count -eq 0) { throw 'approver token was not issued (see stderr above)' }
  Write-Output $admin[0]
  Write-Output $approver[0]
}

function Start-Server {
  if (-not (Test-Path $EnvFile)) { throw "missing $EnvFile" }
  Ensure-FirewallRule   # before any early return: a rerun must also heal a missing rule
  $running = @(docker ps --format '{{.Names}}' | Where-Object { $_ -eq $Container })
  if ($running.Count -gt 0) { Write-Output "RUN already running: $Container"; return }
  $created = @(docker ps -a --format '{{.Names}}' | Where-Object { $_ -eq $Container })
  if ($created.Count -gt 0) { docker rm -f $Container | Out-Null }
  $volumes = @(docker volume ls --format '{{.Name}}' | Where-Object { $_ -eq $Volume })
  if ($volumes.Count -eq 0) { docker volume create $Volume | Out-Null }
  $id = docker run -d --name $Container -p "${Port}:8463" --env-file $EnvFile -v "${Volume}:/data" $Image @ServerArgs
  if ($LASTEXITCODE -ne 0) { throw "docker run failed with exit code $LASTEXITCODE" }
  Write-Output "RUN started: $Container ($id)"
}

function Invoke-Status {
  Write-Section 'container'
  docker ps -a --filter "name=^/${Container}$" --format '{{.ID}}|{{.Image}}|{{.Names}}|{{.Status}}|{{.Ports}}'
  Write-Section 'image'
  docker images --format '{{.ID}}|{{.Repository}}:{{.Tag}}|{{.Size}}' | Where-Object { $_.Contains('|' + $Image + '|') }  # literal: -like is a whole-string match
  Write-Section 'volume'
  docker volume ls --format '{{.Name}}' | Where-Object { $_ -eq $Volume }
  Write-Section 'prefix-hits'
  Get-PrefixHits
  Write-Section 'stage-dir-exists'
  Write-Output (Test-Path $Stage)
  Write-Section 'logs'
  $running = @(docker ps --format '{{.Names}}' | Where-Object { $_ -eq $Container })
  if ($running.Count -gt 0) { docker logs --tail 40 $Container } else { Write-Output '(not running)' }
}

function Invoke-Cleanup {
  # 1) every container created from this image (named server container and any --rm leftovers)
  $ids = @(docker ps -a -q --filter "ancestor=$Image" | Where-Object { $_ -match '^[0-9a-f]{12,64}$' })
  foreach ($id in $ids) {
    docker rm -f $id | Out-Null
    Write-Output "removed container $($id.Substring(0, 12))"
  }
  # 2) by name, in case the image was replaced meanwhile (still only ever our prefixed name)
  $named = @(docker ps -a --format '{{.Names}}' | Where-Object { $_ -eq $Container })
  if ($named.Count -gt 0) { docker rm -f $Container | Out-Null; Write-Output "removed container $Container" }
  # 3) volume
  $volumes = @(docker volume ls --format '{{.Name}}' | Where-Object { $_ -eq $Volume })
  if ($volumes.Count -gt 0) { docker volume rm $Volume | Out-Null; Write-Output "removed volume $Volume" }
  # 4) image
  $images = @(docker images --format '{{.Repository}}:{{.Tag}}' | Where-Object { $_ -eq $Image })
  if ($images.Count -gt 0) { docker image rm $Image | Out-Null; Write-Output "removed image $Image" }
  # 5) staging directory (only ever %USERPROFILE%\<prefix>-stage)
  if (Test-Path $Stage) { Remove-Item -Recurse -Force $Stage; Write-Output "removed staging dir $Stage" }
  # 6) the opt-in firewall rule (only ever names starting with the prefix)
  foreach ($rule in @(Get-PrefixedFirewallRules)) {
    Remove-NetFirewallRule -Name $rule.Name
    Write-Output "removed firewall rule $($rule.DisplayName)"
  }
  Write-Output 'CLEANUP done'
}

switch ($Action) {
  'Baseline' { Invoke-Baseline }
  'Import' { Import-Image }
  'Issue' { Invoke-IssueTokens }
  'Run' { Start-Server }
  'Status' { Invoke-Status }
  'Cleanup' { Invoke-Cleanup; Invoke-Baseline }
}

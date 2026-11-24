# takeover.ps1 -- WorkTool .53 全面接管:两条一次性授权(各几秒),之后会话可自主部署/取日志/重启/动设备。
# 用法(PowerShell):
#   cd C:\Users\ivans\PycharmProjects\WorkTool
#   powershell -ExecutionPolicy Bypass -File infra\53-deploy\takeover.ps1
$ErrorActionPreference = 'Continue'
$root = 'C:\Users\ivans\PycharmProjects\WorkTool'
Set-Location $root

# (1) adb: 把宿主 adbkey(手机已「一律允许」的那把)复制进仓库私有目录(local-private 整体 git 忽略)。
#     沙箱每个会话自生成的 key 对手机而言是「另一台电脑」,必须用宿主 key 才能免弹窗直通。
$androidDir = "$root\local-private\keys\android"
New-Item -ItemType Directory -Force $androidDir | Out-Null
$src = "$env:USERPROFILE\.android"
foreach ($f in @('adbkey', 'adbkey.pub')) {
  if (Test-Path "$src\$f") { Copy-Item "$src\$f" "$androidDir\$f" -Force }
}
if (Test-Path "$androidDir\adbkey") { Write-Host "[adb] OK  宿主 adbkey 已就位 -> local-private\keys\android" }
else { Write-Host "[adb] 未找到 $src\adbkey(本机没开过 USB 调试?)——会话连手机时若弹「允许 USB 调试」,勾「一律允许」后点允许即可" }

# (2) SSH: 把会话专用公钥授权到 .53(只需一次;私钥留在 local-private\keys\ssh\wt_53,git 忽略)。
$pubPath = "$root\local-private\keys\ssh\wt_53.pub"
if (-not (Test-Path $pubPath)) { Write-Host "[ssh] 缺 $pubPath"; exit 1 }
$key = (Get-Content $pubPath -Raw).Trim()
if ($key -notmatch '^ssh-ed25519 AAAA[0-9A-Za-z+/=]+ ') { Write-Host "[ssh] 公钥格式异常:$key"; exit 1 }
$remote = "mkdir -p ~/.ssh && chmod 700 ~/.ssh && touch ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys && (grep -qF '$key' ~/.ssh/authorized_keys && echo SSH-ALREADY || (echo '$key' >> ~/.ssh/authorized_keys && echo SSH-AUTH-OK))"
Write-Host "[ssh] 用你本机对 friend@192.168.5.53 的访问授权会话公钥(可能提示密码)..."
ssh -o StrictHostKeyChecking=accept-new friend@192.168.5.53 $remote
if ($LASTEXITCODE -eq 0) { Write-Host "[ssh] 完成。告诉会话「钥匙已好」,部署/日志/重启全部由会话接管。" }
else { Write-Host "[ssh] 失败(退出码 $LASTEXITCODE):确认本机能 ssh friend@192.168.5.53 后重跑本脚本" }

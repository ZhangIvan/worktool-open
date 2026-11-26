# WorkTool-Open 生产部署包

一套 Linux 主机上的生产部署形态：**服务端自己终结 TLS、直接监听公网端口，由 systemd 托管**。
目标是把「能发」变成「一条命令装好、装完即验收、升级失败自动回滚」。

```
 设备 App ── wss://wt.example.com ──▶ ┌──────────────────────────────┐
 业务系统 ◀── https 回调（HMAC 签名）── │ worktool-open-server :443     │
 浏览器  ── https://…/admin/ ───────▶ │ /var/lib/worktool-open/*.db   │
                                     └──────────────────────────────┘
```

## 1. 为什么是这个形态

- **前面不挂反向代理。** 服务端按 IP 的限流与配对防爆破以直连对端地址计数，并且明确不信任转发头
  （`internal/api/compat/iplimit.go`）。挂了 Caddy/nginx，所有设备都会被算成 `127.0.0.1` 这同一个 IP，
  限流变成全局共享。项目自己的 ADR 也是这个口径（docs/06 §4 ③、SR-09「对外必须 TLS」）。
- **必须是公信证书 + 域名。** 产品版 App 只信系统信任库里的 CA，并且拒绝裸 IP 地址。内网 IP + 自签证书
  这条路在产品版上走不通。
- **单二进制 + SQLite**（ADR-02）：运行时零依赖，备份就是 `wt-backup` 一个命令。

## 2. 前提

| 项 | 要求 |
|----|------|
| 主机 | Linux + systemd（Debian 12 / Ubuntu 22.04+ 均可），**1 核 2G 起步即可**，系统盘 ≥ 20G |
| 域名 | A/AAAA 记录指向这台主机；80 与 443（或你选的端口）放行 |
| 证书 | 公信 CA 签发。下面以 acme.sh + Let's Encrypt 为例（自动续期） |
| 发布包 | `worktool-open-server`、`wt-backup`、`admin-ui/`、`kit/`（本目录）、`SHA256SUMS` |

> 主机选在哪：设备在中国大陆时，建议香港/新加坡地域的云主机（免备案、延迟可接受）；若公司已有备案域名
> 与云账号，直接用现有的。不建议把 Cloudflare Tunnel / Tailscale 当生产通道：前者消息内容与设备凭据
> 会经过第三方，后者要求每台设备都装客户端——两者都可以作为零成本试用方案。

## 3. 首次部署（四步）

```bash
# ① 上传并解包（目录里有 worktool-open-server / wt-backup / admin-ui/ / kit/）
tar xzf worktool-open-server-<rev>-linux-amd64.tar.gz && cd worktool-open-server-<rev>-linux-amd64

# ② 安装：落二进制、管理台前端、systemd 单元，生成配置（随机回调密钥）。此时没有证书，不会启动。
#    业务系统不在本机时加 --external-callbacks（服务端默认只允许本机回调）。
sudo bash kit/install.sh install --port 443 --external-callbacks

# ③ 签发证书（脚本会把带真实路径的命令打印出来）。standalone 模式只在签发时临时占用 80 端口。
curl https://get.acme.sh | sh -s email=you@example.com
~/.acme.sh/acme.sh --issue --standalone -d wt.example.com
~/.acme.sh/acme.sh --install-cert -d wt.example.com \
  --key-file       /etc/worktool-open/tls/privkey.pem \
  --fullchain-file /etc/worktool-open/tls/fullchain.pem \
  --reloadcmd 'chgrp worktool-open /etc/worktool-open/tls/privkey.pem && chmod 640 /etc/worktool-open/tls/privkey.pem && systemctl restart worktool-open'

# ④ 启动并验收（设了开机自启与每日备份）
sudo bash kit/install.sh start --domain wt.example.com
```

然后签发令牌（**只显示这一次**，立即存进密码管理器）：

```bash
sudo bash kit/install.sh issue-tokens
#   管理令牌 → 浏览器打开 https://wt.example.com/admin/ 粘贴登录
#   审批令牌 → 管理台「L2 审批」页使用，只用于决议
```

设备端：App 里填 `https://wt.example.com`（或带端口），用管理台生成的配对码配对。

## 4. 冻结的旗标口径（v0.1.0）

`kit/server.env.example` 就是冻结清单，逐项有注释。要点：

- **保持关闭**：v1 兼容面、robot 注册表、组合 D2 注册表、查询保留、可靠面、514/508/239、消息采集。
  这些都没做过生产验收；robot 注册表还和管理台提交有组合冲突。需要时在管理台/后续版本里按能力逐个放开，
  不要在首次部署时一把全开。
- **外网回调**：服务端默认只允许回调到本机（默认拒绝姿态，防止被利用去访问内网/云元数据）。
  业务系统在别的机器上时必须显式放行：`--external-callbacks`，或把 `WT_ALLOW_NONLOOPBACK_CALLBACK` 改成 1
  后 `systemctl restart worktool-open`。回调地址一律用 https（服务端不强制，靠部署纪律）。

## 5. 验收做了什么（`kit/check.sh`）

| 检查 | 含义 |
|------|------|
| `/healthz`、`/readyz` 均 200 | 进程活着、数据库就绪 |
| `/admin/` 200，CSP 含 `'self'`、无 `unsafe-eval`、无通配 | 管理台能加载且安全头正确 |
| 设备接入端点带 WebSocket 升级头访问，返回 101 或 4xx | 握手能到达应用层（TLS、端口、路由都对） |
| 带管理令牌的 `/server-version` 200，且修订号等于发布包 | 跑的确实是这个版本 |
| 错误令牌返回 401/403 | 鉴权生效 |

## 6. 日常

```bash
sudo bash kit/install.sh upgrade --bundle /path/to/new-release   # 健康检查不过自动回滚
sudo bash kit/install.sh rollback
sudo bash kit/install.sh status | restart | check
journalctl -u worktool-open -n 100 -f                             # 日志（stdout 进 journald）
```

- **备份**：`worktool-open-backup.timer` 每天 03:30（随机延迟 ≤30 分钟）用 `wt-backup` 在线快照并校验，
  保留 14 天，落在 `/var/lib/worktool-open/backups/`。恢复见 `docs/ops/BACKUP-RESTORE.md`。
  **快照默认和数据在同一块盘上**——请另外把 `backups/` 同步到别处（对象存储/rsync），这一步没有自动化。
- **证书续期**：acme.sh 自动续期，续期后由 `--reloadcmd` 重启服务端（重启约 1~2 秒，设备会自动重连）。
- **卸载**：`sudo bash kit/install.sh uninstall`（默认保留配置与数据；`--yes` 才删除）。

## 7. 自测覆盖了什么、没覆盖什么

`kit/selftest.sh --bundle <发布包目录>` 在一个演练前缀里把整条链真跑一遍，**33 项全部通过**（2026-11-26）：
无证书只装文件不启动 → 校验和不符的包被拒 → 公网监听 + TLS 启动 → 验收 → 签发令牌（文件 600）并用令牌验收 →
数据库快照与校验 → **用一个起不来的版本升级：失败、自动回滚、服务恢复、验收通过** → 正常升级 → 停止、卸载。

**没有在沙箱里验证、需要真实主机才能确认的**（首次部署时请盯一下）：

1. **ACME 签发**（需要公网域名与 80 端口可达）。
2. **systemd 实际启动与加固项的效果**。单元文件只用了效果确定的加固项，且通过了 `systemd-analyze verify`
   的解析；但沙箱没有 systemd，「服务用户能否读证书、写状态目录」只能在真机上由 `install.sh start` 的验收来证明。
   首次部署如果启动失败，先看 `journalctl -u worktool-open -n 50`；多半是证书文件权限，按 §3 ③ 的
   `--reloadcmd` 里的 `chgrp/chmod` 修。
3. 防火墙/安全组、真机经公网配对与执行。

## 8. 其它形态

- **容器**：`infra/compose.yaml` + `infra/server.Dockerfile` 已有（镜像构建时传 `WT_BUILD_VERSION/REVISION/TIME`）。
  容器直接发布端口时客户端 IP 得以保留；同样不要在前面挂反代。
- **内网离线部署**：产品版 App 只信系统 CA，内网需要一个真实域名做内网解析 + DNS-01 签发的公信证书。
  这是产品版的既定安全姿态（防止被用户自装 CA 中间人），不是部署包能绕开的。

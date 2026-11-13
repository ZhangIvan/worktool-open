# 备份与恢复手册（Backup & Restore）—— X12 车道

- 版本：v1.0（2026-11-13，V2 合同 §十二.X12 车道产物）；负责人：维护组（服务端运维线）
- 关联实现：`server/internal/backup`（快照核心）+ `server/cmd/wt-backup`（CLI）
- 关联演练：`test/e2e/run_x12_backup_drill.py`（可重复隔离恢复演练）
- 关联检查：`test/x12_check_deployment_refs.py`（部署成套性引用一致性检查）
- 合同口径：**只换二进制、只复制主 DB 文件、只看到备份文件都不算恢复验收**；恢复演练须隔离对外传输，恢复后不自动发消息/任务/回调。

## 1. 部署成套文件清单（备份/恢复的对象集）

| 件 | 路径（示例） | 说明 | 备份方式 |
|----|----|----|----|
| 服务端二进制 | `wt-server.exe` / `wt-server` | 构建时注入 `BuildVersion/BuildRevision/BuildTime`（`go build -ldflags "-X 'cn.worktool.open/server/internal/admin.BuildRevision=<git>' …"`） | 文件归档（含 sha256） |
| SQLite 库 | `worktool.db`（+运行期 `-wal`/`-shm` 副件） | 运行中直接复制主文件**不构成备份**（WAL 帧丢失/撕裂） | `wt-backup` 在线快照（§2） |
| 快照+清单 | `snap.db` + `snap.db.manifest.json` | 成套保管；清单记录时点/WAL形态/schema集/表计数/哈希 | 文件归档（双件不拆散） |
| TLS 证书/私钥 | `tls-cert.pem` / `tls-key.pem` | 与监听配置成对；密钥文件不入库（同 `SIGNING.md` 纪律） | 离线加密归档（与口令分开存放） |
| 配置 | 启动 flags / `WT_*` 环境变量 / 管理台持久化设置（库内 `config_state`） | flags/env 不在库内——**随部署清单文件化**（§4 描述符） | 随描述符归档 |
| 管理台 UI（可选） | `-admin-ui <dir>` | 指向仓库 `admin/` 静态目录 | 文件归档 |
| 回调绑定 | 库内 `openapi_callbacks` + `-callback-url/-callback-secret` | secret 不落库——**只能**由部署侧妥善保管 | 部署侧密码学保管 |
| 签名材料 | 见 `docs/ops/SIGNING.md` | APK 签名密钥与口令的备份/保管纪律单列 | 见该文档 |

> 配置双源注意：管理台持久化设置存于库内（随快照走）；flags/env 在库外（随描述符走）。恢复后两者组合的生效值须用 `x12_check_deployment_refs.py` + 管理台「读回」双核。

## 2. 备份（在线，源实例可保持运行）

```bash
# 快照（拒绝覆盖既有目标；源库可为 WAL 运行态——已提交 WAL 帧折入快照）
wt-backup -db worktool.db -out /backup/snap-$(date -u +%Y%m%dT%H%M%SZ).db

# 校验（哈希/完整性/schema 集/表计数/自含性；恢复前与归档后各跑一次）
wt-backup -verify /backup/snap-XXXX.db
```

机制（经 `server/internal/backup/backup_test.go` 实测锁定）：

- 接口 = SQL 层在线备份 `VACUUM INTO`（SQLite 官方口径：备份 API 的 SQL 等价物；modernc.org/sqlite 驱动未把 `sqlite3_backup_*` 暴露为受支持的 Go 接口）。
- 主库+WAL/SHM 处理：源库保持只读不动（不迁移、不改 journal 模式）；快照为**自含单文件**（无需 `-wal`/`-shm`），测试锁定「未 checkpoint 的已提交写入折入快照（实测 57712B 未合并 WAL）」。
- 时点一致性：快照内容 = 备份语句读事务时刻的已提交状态；备份后写入不入快照（RPO 的机制面）。
- schema 成套：`schema_migrations` 版本集逐项保留（v11 时代 = 1..11；v7 旧库快照 = 1..7，恢复后由当前二进制按事务性迁移补齐）。
- 清单旁车 `<snap>.manifest.json`：备份起止时刻（UTC）、源库 WAL/SHM 在场性与尺寸、journal 模式、页数、schema 集、表计数、快照 sha256/尺寸、quick_check/integrity_check 结论。

## 3. 恢复（全新隔离目录；演练口径 = 生产口径）

```bash
# 1) 校验快照 → 放置恢复副本（拒绝覆盖；目标必须是不存在的新路径）
wt-backup -restore /backup/snap-XXXX.db -to /restore/fresh/worktool.db

# 2) 部署成套性引用一致性检查（配套文件/证书密钥/回调策略，§4）
python -I test/x12_check_deployment_refs.py --deployment restore-deployment.json

# 3) 隔离启动（BuildRevision 注入构建的二进制；loopback；**不配回调**）
wt-server -listen 127.0.0.1:18080 -db /restore/fresh/worktool.db
```

隔离纪律（演练逐项断言，生产同样执行）：

1. **禁外发**：恢复实例不配置 `-callback-url`（默认禁）。outbox 待投递行保持 pending、不投递；无设备会话则无指令下发；cron 到期任务只入队不外发。
2. **核对后再放开**：先对账（§5 倒退清单 + 表计数 vs 清单），后按运维决策逐项放开（回调/设备重连/外部监听地址）。
3. **RTO 记录**：从「开始恢复」到「/healthz 200」的墙钟（演练实测口径）；**RPO 记录**：快照 `backupFinishedAt` 之后的已提交写入全部丢失（清单化），生产 RPO 由备份节奏决定。
4. **在途指令**：恢复启动把 `dispatched/acked/running` 翻 `execution_unknown` 并登记 E06/E07/E08 对账（禁止超时推断成败）——这是恢复启动唯一预期的库内写入（`command_events` 边行 + `command_transition` 审计行各 +1/条）。

## 4. 配套文件引用一致性检查

部署描述符（JSON）+ 检查器（标准库实现，恢复点无 Go 工具链也可跑）：

```json
{
  "files": {
    "binary": "wt-server.exe", "database": "worktool.db",
    "snapshot": "snap.db", "snapshotManifest": "snap.db.manifest.json",
    "tlsCert": "tls-cert.pem", "tlsKey": "tls-key.pem", "adminUi": "admin/"
  },
  "expectedSha256": { "wt-server.exe": "<归档时记录的哈希>" },
  "callbackUrl": ""
}
```

检查项：每个引用存在/非空/哈希一致；`database` sqlite 可开 + `quick_check=ok` + `schema_migrations` 连续且 ≤11；`snapshot`↔`manifest` 哈希/尺寸/无副件独立复核；TLS 证书可解析/未过期/证书-私钥公钥配对（cryptography 缺席时降级 PEM 头检查并告警）；`callbackUrl` 空/loopback（非 loopback 判 FAIL——恢复点不得预配外发）。退出码 0/1/2 = 通过/问题/描述符错误。

## 5. 回滚倒退防护清单（恢复旧快照前必查）

恢复旧快照 = 状态回退到备份时点。以下倒退**必然发生且必须可见**（演练与 `server/internal/backup/rollback_regression_test.go` 逐项钉死行为）：

| 倒退面 | 行为（实测钉死） | 恢复前置动作 |
|----|----|----|
| 撤销记录 | 备份后吊销的设备/令牌在恢复副本回到 `active` | 重放吊销（管理台/SQL 对账），核对 `devices.status`/`api_tokens.status` 与吊销台账 |
| 入向 receipt | 备份后记录的 `inbound_events` 缺失；设备重发同 eventId 被当**新帧**受理（dup=false，重新处理+新 receipt） | 对照接收台账确认哪些帧可能重放；重放只发生在隔离副本核定期 |
| 幂等/去重 | 备份后写入的 `idempotency_keys` 缺失；同键重放提交被当**新提交**受理（同业务键两行指令） | 恢复放开提交面前，从上游对账同键重试风险 |
| 旧 pending 复活 | 备份后已 `delivered` 的 outbox 行回到 `pending`/attempts=0 | 重启回调前逐行对账，防重复投递（可见：`wt-backup -verify` + SQL 对比） |
| cron 追帧 | 逾期 enabled cron 在恢复实例照常触发（只入队；无设备会话不外发） | cutover 前停用/后移 `next_fire`，或接受入队后人工核 |

原则：倒退不是静默数据损坏——全部可通过清单计数与状态对比**看见**；看不见的才是事故。

## 6. 演练矩阵与复跑

`test/e2e/run_x12_backup_drill.py`（python 标准库 + 可选 cryptography；全新 out-dir 每跑必新建）：

| 场景 | 覆盖 | 关键断言 |
|----|----|----|
| S1 主演练 | v11 源库在线备份（源实例运行中）→ 硬杀+备份后写入+半迁移破坏（源拒启）→ 隔离恢复 → 启动 → 20s 观察窗 | schema 1..11 成套；表计数 drift 恰=对账写入集；outbox 逐行不动；零新指令/零会话/cron 不触发；回调禁回显；BuildRevision==HEAD；RPO 丢失对象恰=注入集 |
| S1-R 倒退可见 | 恢复副本缺备份后撤销/receipt/幂等键 | §5 前三行逐项「倒退可见」 |
| S3 时代演练 | v7 旧布局快照 → 真半迁移灾难（登记 v8+异形列）→ 源拒启 → 恢复副本上当前二进制完成 v8-v11 迁移 | manifest schema=1..7；恢复后 1..11；业务行完好 |
| S4 引用一致性 | 恢复部署目录（含演示 TLS 对）正反例 | 正例过；错配私钥被拦 |
| LINUX 单列 | `GOOS=linux GOARCH=amd64` 交叉编译产物哈希 | **NOT_RUN**（如实）：Windows 容器无法执行 Linux ELF；目标 OS 启动/运行须在 Linux 环境（物理机/容器/WSL2）以同流程单列复跑，不因交叉编译成功宣称 Linux 通过 |

2026-11-13 实测（证据：`zcode-WorkTool/scratch/2026-11-13-production-delivery-v2/x12/drill-run-2、-3`，26/26 断言两跑全 PASS）：备份 wall 0.55-0.72s（演练规模库，源 WAL 98912B 折入）；RTO 0.24-0.28s（放置 0.03s + 启动 + healthz）；RPO 窗口=备份完成→灾难点（演练注入 0.02-0.03s，生产由备份节奏决定）；完整性=sha256+quick_check/integrity_check 双跑通过。

## 7. 边界与说明

- 演练两跑目录不可复用（脚本强制空目录起步）；演练临时库与快照全部落在演练目录内，不触生产路径。
- `wt-backup` 三模式退出码：0 成功 / 1 校验或快照失败 / 2 用法错误；CI 可直接消费。
- 未来 schema（>11）：`wt-backup` 照常快照（快照不迁移）；server 启动门禁拒绝未来版本——降级恢复须用「旧快照 + 匹配时代的二进制」。

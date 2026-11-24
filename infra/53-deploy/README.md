# .53 服务端救治 / 部署 runbook(R15,2026-11-23)

> 适用症状:A 批取证全部 `execution_unknown`(命令事件只有 E01→E03→E17,设备 0.1~3s 已回 query_result 但结果帧不进状态机)、`/readyz` 返回 503(`db: context deadline exceeded`、各泵 stalled)、L2 提交 409「指令冻结」。
> 已查实的两层病因(详见 `local-private/evidence/2026-11-23/abatch/incident-2026-11-23-freeze.md` 与本文末「诊断依据」):
> 1. **主机级**:盘 99% 满 → SQLite WAL 无法 checkpoint → 写事务超时,12:2x 那次「未登记重启」即同病因。**必须先清盘再优雅重启。**
>    叠加一个**产品缺陷(已修 33bbcfd)**:实时结果路径在结果事务前同步执行 O(保留查询数) 写事务串的保留期 Sweep,失败/超慢即拒结果且仅日志;重连 journal 重放不过 Sweep 照常对账——所以表现为「设备秒回 query_result,exec_result 却迟到 18~90 分钟」。
> 2. **产品级**:FR-53 冻结没有合规解冻出口(E15 人工裁决调度器在册、admin 无路由)+ A 批本地型未登记被当 L2。已修:`33bbcfd` 部署件。

## 0′. 一键版(推荐)

```powershell
cd C:\Users\ivans\PycharmProjects\WorkTool
powershell -ExecutionPolicy Bypass -File infra\53-deploy\takeover.ps1
```

脚本做两件事:①把你本机的 adbkey 复制进 `local-private\keys\android\`;②把会话专用公钥(`local-private\keys\ssh\wt_53.pub`,私钥同目录、git 忽略)授权到 `friend@192.168.5.53`(可能提示一次密码)。跑完告诉会话「钥匙已好」,之后的部署、日志、重启、设备操作全部由会话自主完成。下面 §0 是手工等价步骤。

## 0. 两把钥匙(一次性,让所有会话直通)

沙箱每个会话生成的 adb/SSH 密钥对设备而言都是「另一台电脑」——你本机「一直允许」的是**宿主机的 key**。把宿主 key 放进仓库私有目录(`local-private/` 整体 git 忽略),此后任何会话都能用:

```powershell
New-Item -ItemType Directory -Force C:\Users\ivans\PycharmProjects\WorkTool\local-private\keys\android | Out-Null
Copy-Item C:\Users\ivans\.android\adbkey, C:\Users\ivans\.android\adbkey.pub C:\Users\ivans\PycharmProjects\WorkTool\local-private\keys\android\
```

SSH 同理:当前 .53 上授权的会话密钥(`/tmp/wtssh/wt_deploy`)随沙箱 VM 重启蒸发。两条路选一:
- **A(最小)**:下面第 2~4 步由你在本机 PowerShell 直接执行(用你本机对 `friend@192.168.5.53` 的 SSH 访问)。
- **B(推荐,长期)**:生成一把专用密钥,公钥追加到 .53 的 `~/.ssh/authorized_keys`,私钥放 `local-private\keys\ssh\wt_53`(文件名随意)。此后会话可自行重启/部署/取日志,不必再等你。

```powershell
ssh-keygen -t ed25519 -f C:\Users\ivans\PycharmProjects\WorkTool\local-private\keys\ssh\wt_53 -N '""' -C wt-session-deploy
type C:\Users\ivans\PycharmProjects\WorkTool\local-private\keys\ssh\wt_53.pub | ssh friend@192.168.5.53 "cat >> ~/.ssh/authorized_keys"
```

## 1. 先清盘(必须)

.53 的盘 99% 满,主因是朋友业务占 1.8T。目标:**至少空出 WAL 大小 + 2GB**(上次升级时 WAL 13GB → 需要 ~15GB 空闲)。清之前先看数:

```powershell
ssh friend@192.168.5.53 "df -h /srv; ls -la /srv/worktool-open/server/worktool.db*; free -m"
```

## 2. 传部署件与脚本

```powershell
cd C:\Users\ivans\PycharmProjects\WorkTool
scp local-private/build/wtos-linux-amd64-33bbcfd friend@192.168.5.53:/srv/worktool-open/server/wtos-r15
scp infra/53-deploy/deploy-53.sh friend@192.168.5.53:/tmp/deploy-53.sh
```

部署件身份:`33bbcfd` / sha256 `974d7740246f245ee3d4dbeb52f9daad02ad25a2a7109a65e7fcfaf0568592f4`(在 .53 上脚本会再核一遍)。内容:①实时 exec_result 摄入根因面修复(Sweep 节流+尽力而为、毒化容忍、逐行隔离、失败审计)②readyz 新增 `query_retention` 探针 ③E15 人工裁决路由 ④102/283/301/302/306 登记 L0(305 维持 L2 门)。全仓 `go test ./...` 除已知 flaky 外全绿。

## 3. 重启 / 部署(二选一)

```powershell
# 3A 保守:只重启、不换二进制 —— 用于验证「结果帧不进状态机」是不是环境病
ssh friend@192.168.5.53 "MODE=restart bash /tmp/deploy-53.sh"

# 3B 一步到位:换新二进制并重启(推荐;失败自动回滚到备份二进制)
ssh friend@192.168.5.53 "MODE=deploy EXPECT_SHA=974d7740246f245ee3d4dbeb52f9daad02ad25a2a7109a65e7fcfaf0568592f4 bash /tmp/deploy-53.sh"
```

脚本行为:盘量预检 → 捕获运行进程的 argv/cwd/env → 备份二进制 → SIGTERM 优雅停机 → 换件 → 原样拉起 → 等 `/healthz`+`/readyz` ready(≤90s)→ 失败自动回滚。**不碰数据库、不伪造任何指令终态。** 可加 `CHECKPOINT=1` 在停机窗口做 `PRAGMA wal_checkpoint(TRUNCATE)`(需 .53 装了 `sqlite3` CLI;WAL 大时耗时数分钟)。

期望输出末行:`OK: healthz ok + readyz ready; pid=… sha256=974d7740…`。

## 3b. 管理台静态件(可选,与部署同窗)

admin-next 新增了指令详情里的「人工裁决(E15)」面板与「待核(执行未知)」筛选。dist 不入库,需单独同步到服务端 `-admin-ui` 指向的目录(第 3 步脚本输出会打印运行参数 `argv=… -admin-ui <目录> …`):

```powershell
npm --prefix admin-next run build          # tsc -b && vite build(约 6s)
scp -r admin-next/dist/* "friend@192.168.5.53:<上面的 -admin-ui 目录>/"
```

## 4. 部署后验证 + 解冻(会话侧,自动)

告诉任一会话「.53 已部署,跑 unblock」,或你自己跑(需 Python):

```powershell
python local-private\evidence\2026-11-23\abatch\unblock-53.py
```

它会:①核对 server-version 三证;②用 E15 出清冻结行(仅 execution_unknown 且 outbox 零证据的 L2 行,approver 令牌,落审计);③验证解冻与五型分级;④发 1 发 513 探针并盯事件流——**出现 E05/E09/E10 = 结果摄入恢复**,看门轮可续跑;若仍只有 query_result 没有 E05,则执行第 5 步取日志定谳。

## 5. 日志定谳(仅当第 4 步探针仍失败)

```powershell
ssh friend@192.168.5.53 "cd /srv/worktool-open/server && tail -n 600 server.log | grep -E 'gateway: 结果处理|journal 对账|recent query frame|seq 乱序|deadline|locked|disk I/O|SQLITE|panic|stalled' | tail -n 60"
```

结果帧被丢弃的全部出口都只打日志不进状态机(`server/internal/gateway/v2.go`:`seq 乱序`→4405、`recent query frame rejected`、`结果处理 … : <err>`),这段 grep 能直接给出是哪条路。

## 诊断依据

- 19:44 `/readyz` → `liveness: dead`,`db: context deadline exceeded`,callback_worker/dispatch_pump/cron_loop 全 `stalled`;随后 TLS 直接 EOF。
- 15:4x~18:44 四轮看门逐条核对:enqueue→dispatch 0.4~0.8s,dispatch→query_result 0.13~3s(status=delivered),命令事件恒为 E01→E03→E17 → 推送可达、端侧已执行,**丢的是结果帧进状态机这一步**。
- 12:2x 前同二进制 a40ef18 正常(11:35 的 503:succeeded,E05/E09/E10 齐全)→ 同一二进制在环境劣化后暴露的结构缺陷:实时路径 `handleOrdinaryResultAfterDispatch→HandleResultFromTarget` 在结果事务前同步 `QueryRetention.Sweep`(lock→capture 清理→全表扫描→逐行 ReleaseTx),失败即 `return err`;重放路径 `reconcileOne` 单事务无 Sweep。outbox 落库时刻是铁证:513 cb5a35ed 的 query_result 行 20:46:21.776(派发后 0.2s),exec_result 行 21:04:41.151(与 E12 同毫秒);E12 全部成批出现在设备重连时刻(17:30:59×5/19:18:07×2/21:04:41×1)。
- 12:22:14 的 102 行重启后 404 消失 → 那次重启丢了未 checkpoint 的 WAL(盘满/非优雅停机的典型症状)。

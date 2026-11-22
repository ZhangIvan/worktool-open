# R10 — zcode 闲时执行总控(照抄级)

> 本文件是 zcode 闲时任务的**唯一执行依据**。每次启动:先读完本文件 → 执行 §0 自检 → 读 §1 台账 → 按 §2 优先级取第一张"可做"的任务卡 → 完成后按 §2.9 登记 → 停止。
> **一次启动只做一张卡。做完就停,不要连续开卡。**

---

## §0 启动自检(每次必做,顺序执行)

```bash
cd /sessions/../WorkTool 2>/dev/null || cd C:/Users/ivans/PycharmProjects/WorkTool
pwd   # 必须是 WorkTool 仓库根
git branch --show-current   # 期望:zcode/main(不是也没关系,不要切分支,登记即可)
git status --porcelain | head -30
```

- 若 `.git/index.lock` 存在:等 60 秒重试一次;仍存在 → 本轮登记 `GIT_LOCKED` 后停止。
- 读 `docs/delivery/ZC-TASKS.json`(§1 台账)。若不存在,按 §2.0 创建。
- **环境变量与令牌**见 §3.5。

## §3 全局纪律(违反=该卡作废并登记 VIOLATION)

1. **两次失败即停**:同一命令/UI 流程连续失败 2 次 → 该卡登记 `BLOCKED` + 原因,跳下一张卡。禁止第三次尝试。
2. **不 push、不 tag、不删分支、不 rebase、不改 main**。只允许本地 commit。
3. **禁改清单**(改了=作废):`server/internal/**`、`protocol/**`、`android/core/**`、`android/feature/**`、`android/app/src/main/java/**`(除非任务卡明确列出具体文件)、`docs/05-SUPPORT-MATRIX.md`(只许产提案文件,见 T3)。
4. **git add 只加任务卡列出的路径**,commit message 用卡里给的原文。不 commit 其它任何变更。
5. **设备纪律**(docs/12 全文有效):单条置顶消息的批准已用掉,不再发任何真实写消息;501 若因群沉底失败 → 登记原因,不发消息、不重试超过 2 次;动作间隔 ≥800ms;连企微前台 ≤10 分钟;结束撤离走 HOME,禁 force-stop。
6. **服务端 .53 高频满负荷**:所有 curl 加 `--noproxy '*'`;先探 `readyz` 再做事;ready→做→读回整个链条放在**同一个脚本调用**里(窗口会闪断);任何一步超时/失败立即收手登记。
7. **诚实登记**:失败/跳过/不确定都写台账,禁止粉饰。宁可不完成,不可假完成。
8. **不动 zcode 沙箱之外**:不 ssh 到 .53(除非任务卡明确给命令);不动 lamda(Magisk 模块保持 disable);不动真机系统设置(无障碍/自启动/电池已全部配置好,**任何重装/清数据前先看 §2.T2 的警告**)。

## §3.5 令牌与端点

- 服务端:`https://192.168.5.53:8463`(lab CA 自签;curl 一律 `--noproxy '*' -k`)
- 管理令牌:`local-private/evidence/session20/s20-final.py` 里 `ADMIN_TOKEN=` 行(读文件提取,不要硬编码进任何提交)
- 真机 adb:`/tmp/adb5.sh`(重建方法:§2.T0;设备 192.168.5.78:5555,已授权)
- 设备:Redmi K30 5G / Android 12(MIUI)/ 企微 5.0.13(84802);lab 包名 `cn.worktool.open.lab`
- 通道备忘:**lamda 必须保持禁用**(`/data/adb/modules/lamda/disable` 存在);uiautomator 可用;`input text` 中文会被 IME 全角化——配对输入走 `lab_prefill_host/lab_prefill_code` extras,不走键盘。

---

## §1 状态台账(docs/delivery/ZC-TASKS.json)

每次完成/阻塞一张卡,更新对应条目的 `status` 与 `note`(python json 读写,保持其它字段)。初始台账由 §2.0 创建。状态:`pending → running → done / blocked`。

---

## §2.0 台账初始化(仅当 ZC-TASKS.json 不存在时)

```bash
python3 - << 'EOF'
import json, pathlib
p = pathlib.Path('docs/delivery/ZC-TASKS.json')
if p.exists():
    print('exists'); raise SystemExit
tasks = {
  "order": ["T1","T2","T3","T4","T5","T6","T7","T8","T9","T10"],
  "tasks": {
    "T1": {"title":"提交堆积的工作树变更(分组 commit)","status":"pending"},
    "T2": {"title":"窗口任务:lab 重配对+501#5+UIv2 截图","status":"pending"},
    "T3": {"title":"矩阵翻格提案文件(不动正表)","status":"pending"},
    "T4": {"title":"303→101002 缺口调研与修复","status":"pending"},
    "T5": {"title":"两个 flaky 测试时序修复","status":"pending"},
    "T6": {"title":"5 条文档勘误落地","status":"pending"},
    "T7": {"title":".53 升级 a40ef18+307 验收(需所有者)","status":"pending"},
    "T8": {"title":"admin-next 对齐 DESIGN-SYSTEM","status":"pending"},
    "T9": {"title":"M1.2 六项 UI 偏差(需 Kotlin,谨慎)","status":"pending"},
    "T10":{"title":"分支归档清单(只产清单不删除)","status":"pending"}
  },
  "log": []
}
p.write_text(json.dumps(tasks, ensure_ascii=False, indent=2), encoding='utf-8')
print('initialized')
EOF
```

---

## §2 任务卡(按 order 顺序取第一张 status=pending 且前置满足的卡)

### T1 提交堆积的工作树变更

前置:§0 自检通过。
步骤:
1. `git status --porcelain` 确认变更仍在(列出应含:`android/feature/executor/.../ContactsMemberScope.kt`、`android/feature/executor/.../ContactsMemberScopeTest.kt`、`android/app/src/main/res/**`、`android/app/src/labDebug/res/**`、`admin-next/**`、`design/**`、`docs/delivery/R8*`、`docs/delivery/R9*`、`.github/workflows/server.yml` 等;另有 `android/local.properties`——**它永远不提交**)。
2. 分四次提交(每条命令原样执行;任一步 `index.lock` → 等 60s 重试一次 → 仍锁登记 `GIT_LOCKED` 停止):
```bash
git add android/feature/executor/src/main/java/cn/worktool/open/feature/executor/commands/ContactsMemberScope.kt android/feature/executor/src/test/java/cn/worktool/open/feature/executor/commands/ContactsMemberScopeTest.kt
git commit -m "fix(502): ContactsMemberScope rich-row shape for WeCom 5.0.13 contacts first screen (session21 evidence); +3 tests"
git add admin-next docs/delivery/R8-THREE-END-CLOSURE-PLAN.md docs/delivery/R9-WORKFLOW-ORCHESTRATION.md .github/workflows/server.yml
git commit -m "R8/R9: takeover plan + workflows; admin-next console (lane C); CI -race; UX command readability; de-AI design docs"
git add design/android-ui
git commit -m "WF-D2: Android UI v2 design (preview + spec, ledger language, dark/light)"
git add android/app/src/main/res android/app/src/labDebug/res android/core/accessibility/src/main/res 2>/dev/null; git add android/app/src/main/res android/app/src/labDebug/res
git commit -m "WF-M1: UI v2 tokens (17 dual-theme), hairline cards, 4-state buttons, status dots; layouts re-skinned, ids preserved; dry-run wording"
```
3. `git log --oneline -5` 确认 4 条新提交。
4. 台账:T1 → done,note 写 4 个 commit hash。

### T2 窗口任务:lab 重配对 + 501#5 + UIv2 截图

前置:T1 done。此卡**只在 .53 ready 时做**(见步骤 1);不 ready → 登记本轮 `WINDOW_CLOSED` 后停止(不算失败)。
警告:**设备已装 UI v2 包并配置完毕;不要卸载、不要清数据、不要动系统设置**。
步骤(一个 bash 调用内完成 1-3):
1. 探测:`curl -sk --noproxy '*' -m 15 https://192.168.5.53:8463/readyz` 需含 `"readiness":"ready"`。不 ready → 登记 WINDOW_CLOSED 停止。
2. 真机通道重建(脚本):
```bash
bash /sessions/nifty-gifted-maxwell/mnt/outputs/b1sdk/rebuild.sh
source /tmp/wtenv.sh
/tmp/adb5.sh get-state   # 期望 device
/tmp/adb5.sh shell "dumpsys accessibility | grep -c 'Bound services:{Service'"   # 期望 ≥1
```
   adb5 不在/失败 → rebuild 已重建它。设备不可达(state!=device)→ 登记 DEVICE_GONE 停止。
3. 无障碍计数=0 → `adb5 shell "settings put secure enabled_accessibility_services 'cn.worktool.open.lab/cn.worktool.open.core.accessibility.WorkToolAccessibilityService'; settings put secure accessibility_enabled 1; sleep 4"` 再验。
4. 查配对状态:`curl -sk --noproxy '*' -m 20 -H "Authorization: Bearer $ADMIN_TOKEN" https://192.168.5.53:8463/api/v1/admin/devices`(ADMIN_TOKEN 从 §3.5 文件提取到环境变量)。若 deviceId 含 `914d4fe5` 且 online=true → 已配对,跳步 5。
5. 配对:签码 → prefill 启动 → 点按钮:
```bash
CODE=$(curl -sk --noproxy '*' -m 20 -X POST -H "Authorization: Bearer $ADMIN_TOKEN" -H "Content-Type: application/json" -d '{}' https://192.168.5.53:8463/api/v1/admin/pairing-codes | python3 -c "import json,sys; print(json.load(sys.stdin).get('pairingCode',''))")
/tmp/adb5.sh shell "am start -n cn.worktool.open.lab/cn.worktool.open.app.lab.LabPairingActivity --es lab_prefill_host 'https://192.168.5.53:8463' --es lab_prefill_code '$CODE'"
sleep 3
/tmp/adb5.sh shell "input tap 540 702"
sleep 14
```
   验证:再查 devices 应见 `914d4fe5... online=true`。失败 → 登记配对日志(dump 配对面 TextView)后停止本卡。
6. 501#5(提交前必须企微前台;单发不重试):
```bash
/tmp/adb5.sh shell "monkey -p com.tencent.wework -c android.intent.category.LAUNCHER 1"; sleep 8
CID=$(curl -sk --noproxy '*' -m 25 -X POST -H "Authorization: Bearer $ADMIN_TOKEN" -H "Content-Type: application/json" -d '{"target":"lab-914d4fe5afd958d5","type":501,"params":{"selectList":["朱杰、ovan、嘻嘻哈哈、哒哒哒"]}}' https://192.168.5.53:8463/api/v1/admin/commands | python3 -c "import json,sys; print(json.load(sys.stdin)['commandId'])")
sleep 45
curl -sk --noproxy '*' -m 25 -H "Authorization: Bearer $ADMIN_TOKEN" "https://192.168.5.53:8463/api/v1/admin/commands/$CID" -o /tmp/c5.json
python3 -c "import json; d=json.load(open('/tmp/c5.json')); print(d.get('terminalState'), d.get('errorCode'))"
```
   ec=201010(企微不在前台)→ 重做 monkey+sleep 12 后**仅此一次**重发;其它失败登记原因。
   注意:若群已沉底 → ec=201002 → 登记后停止(不发消息;置顶消息批准已用完,需要所有者再次批准)。
7. UI v2 截图:
```bash
/tmp/adb5.sh shell "am start -n cn.worktool.open.lab/cn.worktool.open.app.MainActivity"; sleep 5
/tmp/adb5.sh exec-out screencap -p > local-private/evidence/2026-11-21/b1-richrow-fix/uiv2-status-final.png
/tmp/adb5.sh shell "input keyevent 3"
```
8. 台账:更新 `local-private/evidence/2026-11-21/b1-richrow-fix/runs.json`(追加 501#5 结果条目;501 succeeded 达 5 条时加 `"b1Complete": true`)与 ZC-TASKS.json T2 → done。若 501#5 因群沉底失败 → T2 status=blocked,note 写明"需所有者批准再次置顶",**继续做 T3**。

### T3 矩阵翻格提案(不动正表)

前置:T2 done(501×5+502×8)。
步骤:
1. 新建 `docs/delivery/R11-MATRIX-FLIP-PROPOSAL.md`,内容:
   - 表:501/502 两行,列=指令号/名称/证据(commandId 清单,从 `local-private/evidence/2026-11-21/b1-richrow-fix/runs.json` 提取)/每型次数/结论"满足 docs/05 ≥5 次铁律,建议翻格"。
   - 明确写:"本文件为提案;docs/05 正表由所有者批准后人工翻转"。
   - 附富行修复说明(ContactsMemberScope 双契约+证据路径)。
2. 台账:T3 → done。

### T4 303→101002 缺口

背景:303(接口连通测试)在企微前台时返回 101002"控制器日志接收器未配置,未确认写入"。需调研:该错误码在 `android/feature/executor` 的产生点、日志接收器配置面在哪、是"缺配置项"还是"缺实现"。
步骤:
1. `grep -rn "101002" android/feature/executor/src/main | head`;定位产生文件与条件。
2. 追配置面:`grep -rn "logReceiver\|日志接收" android/app/src/main/java server/internal/admin 2>/dev/null | head`。
3. 产出 `docs/delivery/R12-303-101002-ANALYSIS.md`:根因判定 + 修复方案(改哪/为何)+ 是否阻塞发布的结论。
4. **不实施代码修改**(方案先行,所有者批准后另开卡)。
5. 台账:T4 → done(note=结论一句话)。

### T5 两个 flaky 测试修复

对象:`server/internal/gateway` 的 `TestV1FlushSkipsPausedDevice`、`server/internal/api` 的 `TestOpenAPIQueueGroup`(时序敏感,偶发失败)。
步骤:
1. `cd server`;`go vet ./...`(需 Go 环境;若无 go,登记 BLOCKED 停止,不要自行装)。
2. 定位两测试中的 sleep/轮询假设,修复为**有界轮询/事件等待**(不许删断言、不许加大 sleep 硬扛)。
3. `go test ./internal/gateway/ -run TestV1FlushSkipsPausedDevice -count=5` 与 `-run TestOpenAPIQueueGroup -count=5` 全绿。
4. `go test ./...` 全绿。
5. commit(仅这两测试文件):`git add <文件>; git commit -m "test: deflake V1FlushSkipsPausedDevice & OpenAPIQueueGroup (bounded wait instead of timing assumptions)"`。
6. 台账:T5 → done。
注意:server 无 Go 环境时此卡做不了 → BLOCKED(所有者沙箱有 Go;可在报告里说明请求移交)。

### T6 5 条文档勘误

来源:11-19 两轮独审的措辞级修复清单。逐条落 `docs/delivery/`(文件与改法以 `AI-Workspace/zcode-WorkTool/deliverables/2026-11-19-release-closure/` 内审查结论为准;若该目录不可达,改为:在 `docs/delivery/R13-DOC-FIXES.md` 登记五条勘误清单+原文出处,标注"待所有者复核后合并")。
五条:①ONSITE-ACCEPTANCE-PLAN S1 版本串预期措辞;②DELIVERY.md 悬空引用;③干跑标记字面(→dry-run);④THREE-END-ASSEMBLY §6 计数来源标注;⑤201113 端侧映射注记。
台账:T6 → done。

### T7 .53 升级 a40ef18 + 307 验收

前置:**需所有者明确批准**(服务重启影响在线设备;机器当前高载)。未获批准 → 保持 pending。
获得批准后按 `AI-Workspace/zcode-WorkTool/deliverables/2026-11-19-production-closure/ONSITE-ACCEPTANCE-PLAN.md` S1-S3(服务端部分)执行:备份→sha256 校验→替换二进制→重启→healthz/readyz/server-version 三证。307 链验收按 S6 五步。
台账:T7 → done/blocked(附证据)。

### T8 admin-next 对齐 DESIGN-SYSTEM

前置:T1 done(admin-next 已提交)。
步骤:
1. 读 `admin-next/design/DESIGN-SYSTEM.md` 与 `admin-next/design/preview.html`;对照 `admin-next/src/ui/tokens.css` 与各 views。
2. 逐项落地 diff(DESIGN-SYSTEM 的 10 条 diff 要点):令牌补齐(暗色双套变量)、组件类名对齐、文案过 §7/§9 禁令(黑名单 grep 清零)。
3. 构建验证:`cd admin-next && npm run build`(Node 在沙箱可用;若 npm 不可用登记 BLOCKED)。
4. **不做**路由行为对账(等 C2 平价门禁另卡)。
5. commit:`git add admin-next; git commit -m "C2: admin-next tokens/views aligned to DESIGN-SYSTEM (dark dual-theme, black-list copy cleaned)"`。
6. 台账:T8 → done。

### T9 M1.2 六项 UI 偏差

前置:T1 done。六项(见 M1 交付报告已知偏差):底栏图标选中态、分段控件选中态、三段链路状态点、配对/引导图标 ImageView 化、探针 ✓/✗ 字面量、最近指令卡数据源。
步骤:逐项评估"改 res+微改 .kt 是否安全"(不动执行器/协议逻辑);每项单独 commit;任何一项涉及 DeviceSessionLoop/SessionRuntime/执行器 → 跳过该项登记 DEFERRED。
说明:此卡允许改 `android/app/src/main/java/cn/worktool/open/app/` 的 **UI 相关文件**(MainActivity.kt 的 tab 选中态/图标注入、NodeTree 无关文件),但禁止触碰协议/执行器/会话回路。若判断不准 → DEFERRED。
台账:T9 → done/partial。

### T10 分支归档清单

步骤:
1. `git branch -a | wc -l; git branch -a` 导出全分支。
2. 产出 `docs/delivery/R14-BRANCH-ARCHIVE-PLAN.md`:保留名单(zcode/main、release-*、audit/*、codex/503-*、codex/production-closure-20261119、codex/release-closure-20261119 等 11-19/11-20 相关)、归档名单(其余 codex/* 与 fix/*:先 `git tag archive/<名>` 再删的命令清单)、执行方式说明("由所有者复核后自行执行,zcode 不执行删除")。
3. 台账:T10 → done。

---

## §2.9 每卡完成后的固定动作

1. 更新 `docs/delivery/ZC-TASKS.json`(status/note;log 追加一行 `ISO时间 卡ID 结果一句话`)。
2. `git add docs/delivery/ZC-TASKS.json`(连同该卡产出的文档/代码已在卡内 commit 过);commit message:`zc: <卡ID> <done/blocked> - <一句话>`。
3. **停止本轮**。输出:卡 ID、结果、下一步建议。

## §2.10 明令禁止的"发挥"

- 不要"顺手"修复清单外的问题(发现了→写进台账 log)。
- 不要升级依赖/换库/重构。
- 不要给 docs/05 正表翻格(只许 T3 提案)。
- 不要尝试解锁 203(那是 B2 车道,需所有者逐批准)。
- 不要重装/清数据/重启真机上的任何东西。
- 不要把令牌写进任何提交文件。
- 界面文案一律过禁令黑名单(诚实/舰桥/干跑/零遥测/——/·串联/全大写眉题)。

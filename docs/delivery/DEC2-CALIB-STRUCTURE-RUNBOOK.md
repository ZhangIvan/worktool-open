# DEC-2 取证 runbook——聊天页+采集页脱敏结构采集（预备件，未授权不执行）

状态：**PREPARED-NOT-AUTHORIZED**（WAVE4 L3 卡产物，2026-11-14）。
本文件是 DEC-2（真实取证实捕）的操作预案：它本身不构成授权、不开启任何采集面；
执行前置 = 用户对 DEC-2 的具体授权（WAVE4-MASTER-PLAN「仍待用户真批（T3）：DEC-2
实捕执行」；EXECUTION-BASELINE G4-CALIBRATION 子门「单独获具体授权进入窗口处置与
校准子批；失败停不重试」）。授权未落地前，本 runbook 中的任何命令都不得执行。

## 0. 目标与范围

为 CALIBRATION-C/D/E（RoomPageStructure 真实结构常数替换，见
`android/app/src/main/java/cn/worktool/open/app/MessageRoomReader.kt` 的
TODO(CALIBRATION-C) 与 `CaptureProfileRegistry` 生命周期）补齐两块脱敏结构证据：

| 目标屏 | 定义 | 现状缺口 |
| --- | --- | --- |
| 聊天页（单会话房间页） | readRoom 校准目标：消息列表容器/行气泡外层/入站方向标记/正文容器/标题栏结构 | g4-evidence `CALIB-FINDINGS.md` #6：首轮两试未达（输入法焦点），仅沿用旧校准**待 live 复验** |
| 采集页（消息主列表→采集链路入口） | 会话列表结构（n45/ibi/gnv 族稳定性复核）+ 持续采集入口侧结构 | `CALIB-STRUCTURES.json` 01-message-main 已有 2026-11-12 版本；本轮仅做**差分复核**（版本/结构漂移登记），不重复全量采集 |

不在范围：任何正文/人名/媒体内容（脱敏结构=class/id/bounds/标志/textLength，见 §3）；
发送链路动作（另行授权）；生产采集启用（D-3，独立裁决链）。

## 1. 合法取证先例（格式与纪律引用）

- 证据目录：`C:/Users/ivans/Documents/Codex/2026-11-05/task/zcode-goal-delivery-d033877f-20261111/g4-evidence/`
  - `CALIB-STRUCTURES.json`——脱敏结构格式：每屏一组节点行，字段仅
    `class/resource-id/bounds/clickable/scrollable/editable`（+标签白名单命中时的
    `label`）；**不存原文/人名/正文**；
  - `CALIB-FINDINGS.md`——结论件格式：方法+版本+设备号段、跨版本稳定性标注、
    诚实失败记录（#6 即先例：两试未达按纪律停止，不硬闯）；
  - `calib-capture.py`——主机侧脚本纪律：标签白名单、`dump_window_hierarchy`
    只读、UI 动作 ≥3s 间隔。
- 本仓 lab 通道（更强脱敏）：`LabStructureProbeCore.snapshot` 输出仅
  `depth|class|id|bounds|children|clickable|checked|editable|textLength`，
  **无任何文本**（长度不可匿名除外，故仅入 lab 本地文件，绝不入业务回执/日志/网络）。
- 本 runbook 产物命名沿用先例：`CALIB-CHAT-PAGE.json`、`CALIB-CAPTURE-PAGE.json`、
  `CALIB-FINDINGS-W4L3.md`（登记差分结论）。

## 2. 入口骨架（已入树，未执行）

`android/app/src/labDebug/java/cn/worktool/open/app/lab/LabCalibStructureCaptureSkeleton.kt`
（labDebug 源集；**不在任何 manifest 注册，无任何触发面**；KDoc 标注「仅授权后执行」）：

- 授权：`CalibCaptureAuthorization.of(authorizer, tokenHex)`——64 位小写十六进制
  token + ≤128 字节 authorizer；缺省/伪造一律 `UNAUTHORIZED`，不消耗额度；
- 额度：单屏 ≤2 次、全程 ≤6 次、相邻读取 ≥3000ms；放行即计数（read-once）；
- 读取：`LabStructureProbeCore.snapshot` 预算（2s/1000 节点/128KB/深度 20）与脱敏；
- 拒绝码词表：`UNAUTHORIZED` / `QUOTA_INTERVAL_NOT_ELAPSED` / `QUOTA_SCREEN_EXCEEDED` /
  `QUOTA_TOTAL_EXCEEDED` / `PROBE:<code>` / `OK`。

DEC-2 获批后的接线（**届时另批执行，本 runbook 不预置**）：参照既有 debug 通道
`LabStructureSnapshotReceiver`（DUMP 保护广播+nonce+30s 冷却+AtomicFile 只读一次）
为骨架补注册面与主机编排（adb 通道模式），接线提交须独立审计后才可上设备。

## 3. 步骤（授权后逐屏执行；每步留痕到 §5 目录）

1. 前置自检：授权令牌铸造记录（who/token 前缀/时间）写入操作日志；确认目标版本
   = 现网版本（版本号入产物 metadata，版本漂移即停）；
2. 聊天页：进入任一**测试用**会话（不含真实私人数据），稳定 ≥3s 后读取一次；
   成功（OK）即停该屏；失败（PROBE:*）间隔 ≥3s 重试一次；两试未成 → 停止并记录
   （先例 CALIB-FINDINGS #6 纪律：不硬闯、不换目标凑数）；
3. 采集页（消息主列表）：同上，两试为限；
4. 导出：脱敏结构 JSON（先例 §1 字段格式 + 本次读取的 status/时间戳/版本号）
   → §5 指定 scratch 目录；**不落设备长期存储**（沿 lab 只读一次+导出即删原件）；
5. 登记：`CALIB-FINDINGS-W4L3.md` 记录结构结论/漂移/失败事实；哈希（SHA-256）回填
   交付件；若材料将进入校准 profile 流程，须按 `CaptureProfileRegistry` W4-L3 签署面
   （signed-by/at/version 绑定 profileId+descriptorSha256）铸造人工签署——无签署的
   DEVICE_CALIBRATED 出身在机制上不可 ACTIVE。**强制前置（W6-L3 F1，DEC-2 裁决包
   生效条件）**：DEC-2 落真实签署时，签署绑定面必须纳入 reviewRecordBytes——当前
   结构标记期绑定仅 profileId+descriptorSha256，不含 review record（同 profileId+
   同 descriptor 换装 review record 可通过绑定校验）；结构标记期无权威损失、代码
   不改，真实签署实现时一并纳入绑定面并补定向测试，裁决包闭合前必须完成此项。

## 4. 额度与停止条件（读取次数上限）

| 维度 | 上限 | 超限行为 |
| --- | --- | --- |
| 单屏读取 | 2 次（一次成功即停） | `QUOTA_SCREEN_EXCEEDED` → 该屏终止，不重试 |
| 全程合计 | 6 次（跨屏不重置） | `QUOTA_TOTAL_EXCEEDED` → 整批终止 |
| 相邻读取间隔 | ≥3000ms | `QUOTA_INTERVAL_NOT_ELAPSED` → 等待后可再试（不消耗额度） |
| 单次读取预算 | 2s/1000 节点/128KB/深度 20 | `PROBE:*` → 按单屏两试纪律计 |

停止条件（任一即停，不补扫不换 nonce 重跑）：授权缺失/令牌校验失败；两试未成；
全程额度耗尽；目标版本与授权时声明不一致；出现先例「追加发现」级异常（如新的
常驻浮层/AI 助手窗口面）——记录事实后停止，另批处置。

## 5. 数据去向与回收路径

- 原始导出目录（授权执行时创建）：
  `C:\Users\ivans\AI-Workspace\zcode-WorkTool\scratch\<执行日>-dec2-calib\calib-structures\`
  （CALIB-CHAT-PAGE.json / CALIB-CAPTURE-PAGE.json + 操作日志）；
- 交付登记：哈希与结论进入
  `C:\Users\ivans\AI-Workspace\zcode-WorkTool\deliverables\<执行日>-...\`（W6 审计后）；
- 回收路径：中间件经用户确认不再需要后，仅经
  `C:\Users\ivans\AI-Workspace\tools\recycle-exact.py` 回收（进回收站，留回执；
  **禁 purge/永久删除**；回收 ≠ 释放 C 盘空间）；设备端导出后的原件随下一次
  lab 结果覆写（通道本身只读一次+单槽覆写，无累积）。

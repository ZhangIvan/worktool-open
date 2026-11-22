# R9 — 后续需求 Workflows 编排总纲

- 日期:2026-11-20(接 R8 真机接管轮;当天真机执行链已 100% 打通,详见 R8 §8)
- 性质:后续全部需求以**工作流(workflow)**为单位编排:每条 WF 有触发条件、阶段门禁、产物、执行者(主会话 Claude / 子 Agent / 用户拍板),可独立推进、可并行、状态可盘点。状态机:`READY → RUNNING → GATED(等门禁) → DONE`。

## 全景与并行关系

```
WF-D1 管理台设计 ────── DONE(今日,preview.html+DESIGN-SYSTEM.md)
WF-D2 App UI 设计 ───── DONE(今日,preview.html+ANDROID-UI-SPEC.md)
        │                        │
        ▼                        ▼
WF-C2 admin-next 落地    WF-M1 Android UI v2 落地
        │                        │
        └───────┬────────────────┘
                ▼
WF-B1 校准灌装(主线关键路径)──► WF-B2 203 解锁
                ▼
WF-A1 发布门对账 → v0.1.0 tag
WF-D3 仓库治理(随时可做,不阻塞)
```

关键路径 = **WF-B1 → WF-B2 → WF-A1**(决定何时能打 tag);C2/M1 为体验线,与主线并行。

---

## WF-B1 校准数据灌装(状态:READY,关键路径)

- 触发:R8 执行链贯通(已满足)。
- 步骤:
  1. **原料盘点**:session21 九份真实 UI 树(contacts/workbench/chat/group-settings/search/msg-home×2/me-page)+ docs/calib/chat-evidence-5_0_13-84802.json + 503 资产 wecom-5_0_13-84802.json(18 条结构断言)→ 提取 5.0.13/84802 的节点 id/选择器事实。
  2. **缺口 dump**:在真机上(uiautomator 已可用)对 企微 通讯录页/群列表页/搜索结果页 dump 当前 UI 树,补 session21 未覆盖的锚点(群列表行、联系人区块)。
  3. **规则包生成**:产出 accessibility_rules 外置规则包(混淆 id hlo/l_8/o6j 逐条映射),结构对齐 WeworkScreenRules 消费面。
  4. **灌装验证**:lab 通道下发 501/502 → 终态回执 ec=0;失败即回到步骤 2(两次失败停,按规程)。
  5. **取证入册**:每型 ≥5 次真机回执(docs/05 铁律)→ 证据入 local-private/evidence/<date>/ → 矩阵翻格提案(用户过目后落 docs/05)。
- 门禁:G-B1.4 全绿才许进 B2;G-B1.5 矩阵翻格须用户点头。
- 产物:规则包文件 + 5×2 回执证据 + docs/05 翻格 diff。
- 执行者:Claude(真机侧现在完全由 Claude 掌控,5555 通道)。

## WF-B2 203 可信发送解锁(状态:GATED on B1)

- 步骤:裁决书(已在 R8 §8.4 给出 B1 签名与七契约裁决,203 产品决定待用户一句确认)→ DEC-2 live 校准链(依赖 B1 的规则包+采集授权面)→ durable claim 全链取证 → 203 干跑×N → 真实发送一次(用户点头+现场)。
- 门禁:每步独立授权;真实发送为不可逆动作,须用户明示。
- 产物:203 矩阵翻格 + 校准 dossier 更新。

## WF-A1 发布门对账 → v0.1.0(状态:READY,依赖 B1 完成度)

- 步骤:.53 服务端升级至 a40ef18(307 链验收 S6)→ WF2 回路级测试包(需产 debug APK 构建)→ 303 的 101002 缺口处置 → flaky 修复(V1FlushSkipsPausedDevice/QueueGroup 时序容差)→ 5 条文档勘误落地 → docs/04 §5.1 逐项对账 → 用户批准 → tag v0.1.0 + Releases(附件 sha256+签名指纹,secrets/worktool-open.jks 已备)。
- 门禁:发布门全绿+用户批准。
- 执行者:Claude 备料,用户扣 tag扳机。

## WF-C2 admin-next 落地(状态:READY;设计已完成)

- 步骤:tokens.css 升级到 DESIGN-SYSTEM.md 令牌(含暗色双模式)→ 组件逐个对齐 preview.html 视觉 → 视图重走查(Chromium 截图比对)→ wq2 平价矩阵复用(admin-next 对 20 路由行为对账)→ 切默认(Go -admin-ui 指向 admin-next dist)。
- 产物:admin-next v0.2 + 平价报告。
- 执行者:子 Agent(设计→实现同一套人马可续用 SendMessage 续聊)。

## WF-M1 Android UI v2 落地(状态:READY;设计已完成)

- 步骤:按 ANDROID-UI-SPEC 三步迁移(保 id、零逻辑改动起步)→ 亮/暗两套 values 资源 → 真机走查截图(5555 通道)→ lab APK versionName 递增 → 不触碰任何执行器/协议代码(UI-only diff)。
- 产物:android UI v2 + 走查截图入册。
- 执行者:子 Agent 实现,Claude 真机验证。

## WF-D3 仓库治理(状态:READY,随时)

- 步骤:184 分支归档清单(保留 zcode/main+release-*,余者批量 tag 后删,命令清单交用户)→ main 快进或显式弃用声明 → git lock 竞争协调(多会话共用仓库的提交纪律)。
- 门禁:删除动作须用户执行。

---

## 今日已完成(2026-11-20)

| WF | 产物 | 位置 |
|---|---|---|
| WF-D1 管理台设计 | preview.html(4 屏,亮暗双模,零外联)+ DESIGN-SYSTEM.md | `admin-next/design/` |
| WF-D2 App UI 设计 | preview.html(5 屏手机框)+ ANDROID-UI-SPEC.md(17 令牌双套+XML 映射) | `design/android-ui/` |

两稿共同语言:**调度台账/设备台账**——瓷白面、墨字、发丝线、墨青唯一交互色、彩色只表状态(实心=已发生,描边=未证实)、数字全等宽、零渐变零阴影零 emoji。用户验收 preview 后,C2/M1 即按稿施工。

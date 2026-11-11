# R4：总 Goal 批——C1 持久接纳合同、CHAIN-A 指令链、U2 批1、O1 运维

起点 d033877f；本切片为 zcode-goal-delivery-d033877f-20261111 总 Goal 首批。只做离线实现、独审、
集成与统一构建准备；不部署、不安装、不提交任务、203 关闭、机器人未绑定、无任何实机操作。

## 集成谱系（本切片四个合并提交）

| 合并 | 车道 | 内容 | 审计 |
|---|---|---|---|
| 51a412c | W4 admin | 工作台失败原因（内联字段消费消 N+1）/401-403 行内区分/超时失败分列 | W6-R1 APPROVE-WITH-CONDITIONS→F04 修复闭环 |
| faa0046 | CHAIN-A executor | 511 goBack 失败传播+跨页重找；205/208/209/218 发送后上屏后验（204 冻结同构） | W6 专项 APPROVE-MERGE |
| 4276093 | W3 server | capture_receipt_v1 marker/只读探针/原始字节口径（合同 v1.3）+列表内联摘要/commandId 过滤/版本端点 | W6 三轮复核 APPROVE-MERGE |
| 8f718f8 | W2 android | capture_receipt_v1 账本（先落盘后发送/消费 marker/加密探针/dataState 词表） | 同上 |

## 跨端合同（C1-CAPTURE-RECEIPT-CONTRACT.md v1.3，唯一权威）

- 端侧账本只记身份+摘要（零正文/密文落盘），先落盘 PENDING 后发送，CONFIRMED 需 marker eventId+摘要匹配或缺省。
- 摘要=hex(SHA256("incoming-text-snapshot-v1:"+单 item 原始明文字节))；服务端 admission/marker/探针三路径同口径
  （存储 body=当次解密原始字节，v1.3）；与 observation 存储 HMAC 摘要解耦（v1.1 裁决）。
- 探针 socketType=2 加密无正文，SELECT-only，沉默=UNKNOWN；每重连一轮、每条 ≤3 次、间隔 ≥30s（进程内计时=已裁决已知偏差）。
- 共享 golden fixture：protocol/fixtures/capture-receipt-golden.json（W2 生产形态字节）；root 三方核验 BYTE-IDENTICAL。
- 兼容：旧服务端+新端→24h 自然 EXPIRED 无帧风暴；新服务端+旧端→marker 单向消费不回帧；生产默认关闭。
- 已知保守边界：跨版本（canonical 旧行）同 eventId 冲突误判 conflict→端侧 EXPIRED（legacy 行不重写）。

## 验证与审计

- 独审：W6 三轮（R1 全清单审计 7 findings→v1.2 修复→复核#2 发现 F08→v1.3 修复→复核#3 七项全 CLOSED）。
  全部 findings/裁决/关闭记录见 goal 交付目录 AUDIT-FINDINGS.json。
- root 独立复跑：admin 13/13+26/26（两次）；server gateway/store/admin 全 ok（三次）；android targeted+回归全绿（三次）；
  golden 三方核验两轮 BYTE-IDENTICAL；备份恢复演练三程序 PASS。
- 证据根：C:\Users\ivans\Documents\Codex\2026-11-05\task\zcode-goal-delivery-d033877f-20261111。

## 未闭合（如实）

- Q1 剩余：226 跨端契约冲突（messageId vs 原文匹配）待裁决；510 SR-06 打包脱敏冲突；509 字节通道未冻结；
  各指令实机验收一律 G4。七项未定义（215-217/231-232/241-242）维持不可用待用户首发裁决。
- U2 剩余：采集/撤销 UI（待 C1 生产启用决策）；浏览器布局验收 live-gated。
- C1 生产启用：flag 默认关闭；真实页面校准归 G4-CALIBRATION 独立子门。
- Linux 运行 NOT_RUN（本机无运行时）；真机 ANR/冷启动归 G4。

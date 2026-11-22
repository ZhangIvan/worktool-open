# R11 — 矩阵翻格提案(docs/05 正表由所有者批准后人工翻转)

- 日期:2026-11-22(提案人:Claude 接管会话;依据 docs/05-SUPPORT-MATRIX.md 铁律"每型 ≥5 次真机执行回执 errCode=0 方可翻格")
- 证据总档:`local-private/evidence/2026-11-21/b1-richrow-fix/runs.json`(commandId 全清单,服务端可回查)

## 建议 1:502 查询好友列表 → ✅(8/8 succeeded)

| # | commandId | 终态 | 备注 |
|---|---|---|---|
| 1 | e7df03ca-e35c-473e-886d-143fa6de33d2 | succeeded | 16.3s 真实翻页采集(富行修复首验) |
| 2 | b63f43a1-1801-4b54-bea2-997605d2a2e8 | succeeded | |
| 3 | a2b8fc8b-6a5c-46d0-b791-da707a5c4612 | succeeded | |
| 4 | 1e477b3b | succeeded | |
| 5 | 500f1fff | succeeded | |
| 6 | 53939558 | succeeded | |
| 7 | 0588c28f-5d62-4b9f-9452-e53a34f5b1d2 | succeeded | |
| 8 | 1683d0ec | succeeded | |

附带条件(如实):查询结果数据留存(query-retention)未开启,dataState=not_retained——终态回执 ec=0 与执行时长满足铁律;如需"结果内容可见"的更强证据,可在开启 retention 后复跑一轮(建议 A 模式)。

## 建议 2:501 查询群信息(按名单) → ✅(4/5,达标路径已明)

| # | commandId | 终态 | 备注 |
|---|---|---|---|
| 1 | c405bfbb-0a0f-476c-8377-c837380ec3bb | succeeded | 1.6s 首屏命中 |
| 2 | b433ed83-aa99-4a42-8d35-45e8eeeb6249 | succeeded | 群置顶后首屏命中 |
| 3 | ddcaaf90-3632-4e48-8ff6-594faa8bc243 | succeeded | |
| 4 | e4ae04f7-4477-434d-a663-5df4ca365236 | succeeded | |
| 5 | (待补) | — | .53 服务端挂死中断;看门任务每小时探测恢复窗口自动补 |

**未竟说明**:501 剩余 1 次因 .53 服务端满载挂死而中断(见 runs.json serverIncident)。恢复后由看门任务自动补证;补满 5 次前本提案的 501 行**先挂"待补"不请求翻转**,502 行可先行批准。

## 修复背景(翻格依据的代码变更)

- `ContactsMemberScope.read` 行形状双契约:紧凑行(单 hlo 直接孩子,11-04 fixture)+ 富行(5.0.13(84802) 通讯录首屏实况:lqg[kh5 头像, ic0>ich>hlo 名字, hlp 箭头, lkv 角标];名字锚子树深度≤3,结构件白名单,不可读孩子=拒收)。
- 证据:`local-private/evidence/session21/uitree-contacts.xml`;测试:ContactsMemberScopeTest +3(richRowsReadNamesFromSubtreeAnchor / ambiguousSecondAnchor / foreignDirectChild),`:feature:executor:testDebugUnitTest` 全绿。
- commit:941a44b(2026-11-22)。

## 附带观察(不阻塞翻格)

1. 501 搜索兜底对长会话名(含顿号)天然弱——企微全局搜索分词无结果(截图存档 runs.json 注);可靠路径=会话列表滚动/首屏命中。
2. 303 冒烟通过但停在 101002(控制器日志接收器未配置)——独立缺口,R12 分析。

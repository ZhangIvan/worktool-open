# 外链资源域名白名单（SR-11）运维手册 —— R15-FILE-DOMAIN

- 版本：v1.0（2026-11-29）；负责人：服务端管理面线
- 关联实现：`server/internal/admin/file_domains.go`（接口）+ `server/internal/store/sqlite/sqlite.go`
  （`allowed_file_domains` 表：`ListAllowedFileDomains*` / `PutAllowedFileDomainTx` / `DeleteAllowedFileDomainTx`）
- 关联判定：`server/internal/scheduler/guard.go checkFileURLDomains`（**校验语义单一事实源，本手册只讲登记，不改判定**）
- 关联界面：`admin-next/src/views/Settings.tsx`「外链资源域名白名单(SR-11)」块
- 关联测试：`server/internal/admin/file_domains_test.go`（含变异验证）、`admin-next/src/views/fileDomains.test.ts`、
  `admin-next/src/api/fileDomains.test.ts`、`test/e2e/admin-next/admin-actions-e2e.mjs` F 段（真点击 + 服务端读回）

## 1. 它解决什么

调度器在提交**含 `fileUrl`** 的指令（224 推送链接 / 210 小程序 / 211 腾讯文档 / 218 文件 / 208 / 209 …）时，
要求 `fileUrl` 的域名 ∈ 白名单：精确匹配或子域匹配（登记 `example.com` 即放行 `cdn.example.com`）。
**默认零域 = 全部拒收**（提交面返回 `FILE_DOMAIN_NOT_ALLOWED`，仅审计不入队）。此前这张表只有存储层方法、
没有任何管理接口/旗标/界面——生产上所有带 `fileUrl` 的指令都会被拒且无法放行（真机验收只能直接写库）。
2026-11-29 起补齐管理面：两个接口 + 设置页一块。

`fileBase64`（内嵌内容）不受域约束；仅 URL 形态需过白名单。

## 2. 怎么登记

### 2.1 管理台（推荐）

设置页 → 「外链资源域名白名单(SR-11)」：文本框一行一个域名 →「保存白名单」。保存 = **整体替换**：
框里缺席的域名会被移除（有移除先弹确认）；界面即时标出非法行并禁用保存；保存后表格列出
域名 / 添加人 / 添加时间。

### 2.2 接口

两个端点均须**管理令牌**（`Authorization: Bearer <admin token>`，与其它设置读写同口径；
approver 令牌 401、readonly 令牌 PUT 403 `READONLY_SCOPE`——readonly 面白名单冻结在 `GET /tokens`，本面不扩）。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/admin/settings/file-domains` | `{"domains":[{"domain":"…","addedBy":"…","addedAtMs":…}],"count":n}`，按域名排序；空=`[]` |
| PUT | `/api/v1/admin/settings/file-domains` | 体 `{"domains":["a.com","b.net"],"actor":"可选展示名"}`（`DisallowUnknownFields`）。与现状不同时：删除缺席的、插入新增的（`addedBy`=`actor`，缺省 `admin`；`at_ms`=服务端时钟），**相同则不写不审计**（幂等）。响应 `{domains,count,changed,added,removed}`。`{"domains":[]}` = 清空 |

校验（任一非法整体拒绝，400 `INVALID_FILE_DOMAIN`，一个字节都不写）：小写、`[a-z0-9.-]+`——
即**不含 scheme / 端口 / 路径 / 空格 / 大写 / 下划线**、长度 ≤253、单标签 ≤63、首尾不能是 `.` 或 `-`、
不能有连续点；≤64 个（重复项静默去重）。请求体形状错误（缺 `domains`、`domains` 非/null、未知字段、非 JSON、
`actor` >64）→ 400 `INVALID_BODY`。管理台 `src/views/fileDomains.ts domainProblem` 镜像同一规则
（界面额外做 trim + 小写）。

```bash
# 读
curl -s -H "Authorization: Bearer $ADMIN_TOKEN" http://127.0.0.1:8471/api/v1/admin/settings/file-domains
# 整体替换为两个域名（缺席的会被移除）
curl -s -X PUT -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d '{"domains":["cdn.example.com","static.example.net"],"actor":"ops-zhang"}' \
  http://127.0.0.1:8471/api/v1/admin/settings/file-domains
```

### 2.3 审计

有变更时同事务写一条 `kind=file_domain_allowlist`（`GET /api/v1/admin/logs/audit?kind=file_domain_allowlist`）：
`subject=domains`，`detail` 为 JSON `{"added":[…],"removed":[…],"actor":"…","by":"admin-token:<hash16>","count":n}`。
`by` 是管理令牌派生身份（请求体 `actor` 只是展示后缀，不可伪造操作者）。幂等保存不产生审计。

## 3. 边界与如实登记

- **判定不改**：匹配对象是 `net/url` 解析出的 `URL.Host`——**含显式端口、保留大小写**。因此
  `https://example.com:443/x`（Host `example.com:443`）与 `https://CDN.Example.com/x`（Host `CDN.Example.com`）
  都**不会**命中登记的 `example.com`；`fileUrl` 须用不带端口的小写域名形态。白名单接口按规格拒绝端口
  （`127.0.0.1:9` 这类 loopback 带端口的开发地址无法经本接口登记；既有 `scheduler.Service.AddAllowedFileDomain`
  直写路径仍可用于测试夹具）。要让带端口的地址放行，须另行裁决 `guard.go` 的匹配语义（本次明确不动）。
- 白名单不参与配置三态（表-backed，非 `admin_settings` KV，不走 `ApplyPersistedSettings` 重放）。
- 合成验收装配（`-controlled-query-retention-synthetic`，`cmd/server/controlled_retention.go controlledAdminHandler`）
  对非 GET 一律 403，仅放行两条策略开关 PUT；本面在该装配下同样被拒（刻意：该夹具只许策略开关变更）。

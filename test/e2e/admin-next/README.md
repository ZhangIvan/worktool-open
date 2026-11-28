# admin-next 浏览器端到端（E2E）

用无头 Chromium 打开 **admin-next 的生产构建**（由生产服务端二进制经 `-admin-ui` 伺服），走真实用户路径：
登录门 → 总览 → 设备台账 → 提交指令（手机上的**产品版 App** 真实执行并回执）→ 审批闸（管理令牌只读、
审批令牌决议）→ 详情抽屉的 E15 人工裁决 → 全部路由渲染 → 无非预期失败请求、无占位符文案。

admin-next 没有任何单元测试，`tsc` 与 `vite build` 全绿也发现不了下面这些（全部由本 E2E 首次暴露，
2026-11-26）：页面因 CSP 整体空白、提交指令必 400、详情抽屉字段全「—」且 E15 面板不可达、错误令牌可登录、
已决议表数据源错误、队列/采集页请求缺 `target`。

本脚本覆盖的是**主链路**；队列、回调、定时任务、批次、日志导出、治理设置等二级页面的操作按钮它只「访问 +
渲染」，从未点过——那些动作用下面的 `admin-actions-e2e.mjs` 验收（2026-11-27 起）。

## 运行

前置：一台可达的服务端（生产二进制、TLS 或回环明文）、其管理令牌与审批令牌、一台**在线且未处于暂停态**的
产品版设备。脚本里的路由、接口路径、响应字段全部在运行时从 admin-next 源码与真实响应中读取，不手写。

```bash
# 1) 无头浏览器（只需做一次；缺系统库时 ldd 看缺哪个，apt-get download + dpkg -x 到本地再用 LD_LIBRARY_PATH）
npm install playwright@1.49.1 && npx playwright install chromium-headless-shell

# 1b) 设备侧指令下发/查询辅助:device_commands.py(接口路径与字段名同样运行时推导);沙箱里起生产二进制可用 sandbox-server.sh

# 2) 设备前置：确保在线且可执行（掉线则重启 App；处于暂停态则走产品的两步恢复），打印设备号
WT_ADB=<adb 命令(可含参数)> E2E_DIR=<工作目录> WT_AT=<admin token> python3 device-prelude.py   # 依赖同目录 device_commands.py

# 3) 跑 E2E（在装了 playwright 的目录执行 admin-e2e.mjs）
WT_SRC=<repo>/admin-next/src WT_OUT=<证据目录> \
WT_AT=<admin token> WT_APT=<approver token> WT_DEV=<deviceId> \
node admin-e2e.mjs
```

脚本内所有等待都用 Node 侧轮询 + `page.evaluate`。**不要用 `page.waitForFunction`**：管理台页面的 CSP
禁止 `unsafe-eval`，它会立即以 `Refused to evaluate a string as JavaScript` 报错——如果外层 `.catch` 吞掉了，
测试就会在错误的时刻继续往下走（曾因此出现一批「偶发」失败）。

## 断言分组

A 登录门（未登录进入登录门、错误令牌被拒且不持久化、有明确错误提示）；B 总览（舰队在线数反映真实设备）；
C 设备台账；D 提交（dry-run 默认勾选；取消后提交 513 → 真机执行 → succeeded → 台账显示成功）；
E/F 审批闸（未登记类型被拦下；仅管理令牌时只读；持审批令牌决议后条目离开待决表并进入已决议表）；
G 详情抽屉（E15 面板出现、字段显示真实值、界面裁决落 failed）；H 全部路由渲染、未知路由有明确提示、
采集面未启用时有说明；I 无未捕获异常、无非预期失败请求、控制台无脚本错误、无占位符文案、CSP 不含
`unsafe-eval`/通配/外联。

截图与结果 JSON 写到 `WT_OUT`（默认 `local-private/evidence/<日期>/ephemeral/`）。

## 与真实生产的差异（如实登记）

测试机的系统信任库里**临时**装入了一张一次性 CA（产品版只信系统 CA；测试后已卸载并核对恢复），服务端地址
用 `localhost`（经 adb 反向端口），服务端是沙箱里以生产默认旗标启动的生产二进制，而不是正式主机。

## 二级页面真点击 E2E（admin-actions-e2e.mjs，不依赖真机）

```bash
# 前置：admin-next/dist 已构建（npm run build）；一个目录里装了 playwright（同上第 1 步）；
#       服务端二进制从当前 HEAD 构建（见 scripts/release/build-release.sh 的 go build 配方）。
#       浏览器需要 PLAYWRIGHT_BROWSERS_PATH / LD_LIBRARY_PATH（缺的系统库）/ TMPDIR 指向有空间的盘。
bash run-admin-actions-e2e.sh <repo> <server-bin> <pw-dir> <tmpfs 工作目录> <证据目录>
```

脚本自己起回环回调接收器，经**公开配对接口**（`POST /api/v2/pair`，用界面签发的配对码）建立一台永不上线的设备，
于是设备台账有行、各页拿得到设备作用域；排队指令、批次、robot 令牌等前置数据经接口造。随后每个动作都在
界面上**真点**，再经接口读回证明服务端侧生效：设备（配对码有效期 / 暂停 / 恢复 / 解绑）、队列（行 / 插队 /
移除 / 清空 / 清队记录）、回调（新增 / 探测 / 更新 / 删除 / 探测失败路径）、定时任务（预览 / 创建 / 停用 /
启用 / 删除）、批次（提交 / 取消）、日志（边沿与迁移列 / 审计操作者列 / 带鉴权导出 jsonl 与 csv）、治理设置
（guard 往返并恢复 / 令牌轮换当场显示新令牌 / 熔断复位）、审批闸（待决表显示在批的指令 → **驳回**）、
**管理台直提型 102/301/302/305/306/307**（2026-11-28 补目录：发送面板真选中 → 预填=目录 example → 填参 → 取消 dry-run
→ 真点提交 → 服务端读回 queued/L0/载荷一致；305 为刻意未登记的 L2 → 202 待审批、不产生指令、审批页**驳回**；
305 缺 originalContent 在提交时被服务端 400 拒绝）、详情抽屉
（真实边沿名）、采集页（未启用 = 只读提示）。

不覆盖：采集授权启用态（服务端默认不启用）、通讯加密开关（不点，改的是全局会话策略）。L2 只驳回、绝不批准。

等待一律用 Node 侧轮询 + `page.evaluate`（同样不要用 `page.waitForFunction`）。toast 会停留 4 秒多，脚本在每次
动作前给已有 toast 打标，只认动作之后新出现的那一条。结果 JSON、截图、导出样本与服务端日志写在证据目录；
变异验证的做法与结果见 `docs/delivery/R15-RELEASE-GATE-E2E.md` §11。

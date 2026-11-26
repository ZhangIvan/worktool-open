# 发布签名密钥维护说明（Signing & Keystore）

- 版本：v1.1（2026-11-04，脱敏巡检：去除文档中个人代号，负责人统一记为维护组）；负责人：维护组（发布工程线）
- **密钥文件永不入库**（`.gitignore` 已排除 `secrets/`、`*.jks`、`*.keystore`；CI 门禁 G13 强制拦截）

## 1. 现有密钥（首次生成于 2026-11-02）

| 项 | 值 |
|----|----|
| 文件 | `secrets/worktool-open.jks`（PKCS12，仓库根 `secrets/` 目录） |
| 别名 | `worktool-open` |
| 算法/长度 | RSA 2048（SHA256withRSA 签名） |
| 有效期 | 30 年（10950 天，至 ~2056） |
| 口令文件 | `secrets/keystore-pass.txt`（同目录，权限 600；store/key 同口令） |
| 证书指纹 | 见 `docs/ops/CERT-FINGERPRINT.txt`（SHA-256，公开安全，已入库；发布时粘贴至 Release 校验说明） |

> 本文档与指纹文件（`docs/ops/CERT-FINGERPRINT.txt`）已入库；`.jks` 与口令文件**绝不允许**出现在 git 追踪、截图、issue、日志或聊天记录中。

## 2. 日常使用

- **路径解析规则（C-7 修复，W-M4）**：`WORKTOOL_STORE_FILE` 为绝对路径时按原样使用；
  为相对路径时按**仓库根**（`android/` 的上一级）解析。文件不存在时 Gradle 配置期
  响亮失败（不再出现旧实现"相对 `android/` 解析成 `android/secrets/` 永远找不到"
  的缺陷，docs/04 §8 C-7）。
- 本地构建：通过 Gradle 环境变量注入，禁止写进任何受版本控制的文件：
  ```bash
  export WORKTOOL_STORE_FILE=secrets/worktool-open.jks     # 仓库根相对（或绝对路径）
  export WORKTOOL_STORE_PASSWORD=$(cat secrets/keystore-pass.txt)
  export WORKTOOL_KEY_ALIAS=worktool-open
  export WORKTOOL_KEY_PASSWORD=$(cat secrets/keystore-pass.txt)
  ```
- **CI 发布签名（C-7 落地形态）**：GitHub Actions Secrets 配置四项——
  `WORKTOOL_KEYSTORE_B64`（keystore 文件 base64：`base64 -w0 secrets/worktool-open.jks`）、
  `WORKTOOL_STORE_PASSWORD`、`WORKTOOL_KEY_ALIAS`、`WORKTOOL_KEY_PASSWORD`。
  android.yml 的"签名密钥落盘"步骤把 B64 解码到 `$RUNNER_TEMP/worktool-open.jks`
  并以绝对路径写入 `WORKTOOL_STORE_FILE`（GITHUB_ENV）；文件只存在于当轮 runner
  临时目录，不入库、不回显日志、不上传 artifact，job 结束随 runner 销毁。
  四项任一缺失则自动跳过 `assembleRelease`（debug 签名先行）。
  - **配置这四项（2026-11-26）**：`powershell -ExecutionPolicy Bypass -File scripts\release\set-signing-secrets.ps1`
    （需 GitHub CLI 已 `gh auth login`；值只经管道传给 `gh`——不上命令行、不落临时文件、不打印）。
    没有 gh 时在仓库 Settings → Secrets and variables → Actions 手工添加：`WORKTOOL_STORE_PASSWORD` 与
    `WORKTOOL_KEY_PASSWORD` 都是口令文件的内容，`WORKTOOL_KEY_ALIAS` 是 `worktool-open`，
    `WORKTOOL_KEYSTORE_B64` 用下面这条复制到剪贴板后粘贴：
    `powershell -NoProfile -Command "[Convert]::ToBase64String([IO.File]::ReadAllBytes('secrets\worktool-open.jks')) | Set-Clipboard"`
  - **「缺失则跳过」是静默的**：secrets 没配时 job 照样显示成功，只是没有 release APK 产物。发布前确认
    `assembleRelease` 步骤确实执行了。
  - 脚本若中途失败（例如网络原因），可能只有前几项被更新——直接重跑即可（`gh secret set` 是覆盖写，幂等）。
  - 网页手工路径里 `Set-Clipboard` 会把 keystore 的 base64 留在剪贴板（以及开了历史功能的剪贴板历史里）：
    粘贴完执行 `Set-Clipboard -Value ''` 清掉。
- 验签：`apksigner verify --verbose --print-certs app-release.apk` 应显示 `Verifies`、`Verified using v2 scheme …: true`、
  `Verified using v3 scheme …: true`，`Signer #1 certificate SHA-256 digest` 与 `docs/ops/CERT-FINGERPRINT.txt` 一致
  （`keytool -printcert -jarfile app.apk` 只看 v1/JAR 签名，v1 已关闭，不要再用它判断）。
- 签名方案在 `android/app/build.gradle.kts` 的 `signingConfigs.release` 里**显式声明**：v2 + v3 开、v1 关
  （minSdk 26 已不需要 v1）。2026-11-26 更正：本文此前写「v2/v3 由 AGP 默认启用」，实测 AGP 默认只出 v2；
  v3 保留日后「密钥轮换、老用户免重装」的通道（proof-of-rotation），首次发布前开启零成本。

## 3. 备份与保管

- **丢失 = 无法升级安装**（Android 同包名升级必须同签名），因此：
  1. 离线备份两份：加密 U 盘 / 密码管理器附件（jks + 口令分开存放更佳）；
  2. 口令同时记录在密码管理器（勿只存明文文件）；
  3. 备份完成在本文件 §5 登记备份日期与位置（只写位置代号，不写内容）。
- `secrets/` 目录权限：仅当前用户可读（Windows 下属主限定，勿放网盘/共享目录）。

## 4. 轮换与事故处置

- **常规不轮换**（轮换=用户必须卸载重装）。
- 疑似泄露：①立即用旧签名发布一个"停止服务"最终版本；②生成新 keystore（新别名 `worktool-open-v2`）；③公告迁移（新旧指纹同时在 Release 说明公示过渡期）；④调查泄露路径并登记 AUD 事件。
- 密钥演进（如迁 Ed25519/硬件密钥）：仅在新应用包名或大版本迁移时评估。

## 5. 登记表

| 日期 | 事件 | 登记人 |
|------|------|--------|
| 2026-11-02 | 首次生成（RSA2048/30y）；离线备份：待登记（B-1 位置） | zcode |
| 2026-11-26 | 核对密钥证书指纹与指纹文件一致；用本密钥签出候选包 `app-release-signed-e59667d.apk`（v2+v3，sha256 `2644f578…`，未对外发布；同样输入两次构建哈希相同）；GitHub Actions Secrets 四项：待登记；离线备份：仍待登记 | 维护组（Claude 会话） |

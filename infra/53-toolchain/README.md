# 53-toolchain — Android/Gradle 工具链只在 192.168.5.53 的容器里跑

所有者裁定（2026-12-02）：**依赖安装、自测与构建环境一律在 .53 上以 docker 容器部署**；本机 Windows 资源不够不承担，
Claude 会话沙箱同样不堆积工具链（2 核、10 分钟上限、根盘常年满），只做 git / python / adb / ssh 等轻活。

## 一条命令

```bash
bash infra/53-toolchain/android-container-tests.sh <run-name> -- <gradle 任务及选项…>
# 例
bash infra/53-toolchain/android-container-tests.sh final -- :feature:executor:testDebugUnitTest --rerun :app:testDebugUnitTest --rerun
bash infra/53-toolchain/android-container-tests.sh --cleanup      # 收尾：删容器与前缀
```

脚本做的事：把工作树 `android/`（含未提交改动，排除 build/.gradle）与冻结夹具 `protocol/`、`docs/calib` 推到
`.53:/dev/shm/wtclaude-toolchain/src`；首次从 dl.google.com 下载 Linux 版 build-tools 34.0.0 + platform-34 到同前缀 `sdk/`
（按 `repository2-3.xml` 的 sha1 校验）；用主机**已有**的 `eclipse-temurin:17-jdk` 镜像起容器（`--cpus 4 --memory 6g`），
`GRADLE_USER_HOME=/dev/shm/wtclaude-toolchain/gradle-home`，跑 `./gradlew --no-daemon`；结束后打印编译错误、失败用例和各模块
JUnit XML 的**原始统计与 newest 时间戳**（别信 `UP-TO-DATE`；`--rerun` 是任务选项，必须放在任务名**后面**）。

冷启动实测（2026-12-02）：SDK 下载校验 + Gradle 分发包 + 依赖 + 执行器模块编译测试 = 4.5 分钟，1057/0。热缓存下同一任务约 1 分钟。

## .53 现状（2026-12-02 实核）

- `docker 29.6.2`，`friend` 在 docker 组；主机上没有 go/java/gradle/kotlinc；用户命名空间被禁（隔离靠 docker）。
- 根盘 `/` 100%（剩 3.5G）、`/dev/shm` 31G tmpfs 基本空 → **所有缓存放 tmpfs 前缀**，用完 `--cleanup`；不往根盘写、不拉新镜像。
- 主机镜像全是别的团队（`one-*`、`otsuta-*`）的不碰；我方对象只有容器名 `wtclaude-toolchain-run` 与前缀目录，单一前缀、零残留。

## 测试要读的仓外夹具（漏传会假红）

执行器模块 `../../../protocol/risk-levels.json`、`protocol/fixtures/*`；app 模块 `docs/calib/chat-evidence-5_0_13-84802.json`
（从模块目录逐级向上找）。脚本已一并推送；漏掉时症状是 `FileNotFoundException`/`NoSuchElementException` 的 21 个夹具用例失败。

## 边界

- 只负责「环境」；产物与证据仍回仓库 `local-private/` 与 AI-Workspace 回执。
- Android 真机验收的轻量链路（adb over TCP、.53 跑验收服务端二进制、`acceptance.py`）不需要容器。
- 若要在 .53 上做**持久化**工具链（例如 `docker commit` 成 `wtclaude/android-sdk:34` 约 800MB 落根盘），需所有者裁决磁盘占用；
  当前按零残留处理，每次会话重建（代价约 3 分钟下载）。

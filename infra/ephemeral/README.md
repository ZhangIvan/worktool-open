# 临时验收服务器（共享 Docker 主机，零残留）

在一台**别人的、还在给别的测试服务用**的 Docker 主机上，几分钟内拉起一台 WorkTool-Open 验收服务器，用完证明什么都没留下。典型场景：常驻的 .53 被别的业务负载压满（2026-11-25 实测 load 150、swap 用满，设备帧迟到被 4403 断连），需要一台不受干扰的服务器完成真机验收。

## 它保证什么

所有在主机上创建的东西都带同一个前缀，而且只有四类加一条可选规则：镜像 `<prefix>/server:<rev>`、容器 `<prefix>-server`、卷 `<prefix>-data`、暂存目录 `%USERPROFILE%\<prefix>-stage`，以及可选的防火墙规则 `<prefix>-acceptance-<port>`。镜像用 `docker import` 导入本地组装好的 rootfs，不在主机上 `docker build`，所以不会在共享的构建缓存里留东西，也不需要拉基础镜像（离线可用）。脚本从不 prune、从不碰不带前缀的对象、不改 Docker 或 Windows 的任何设置。

`baseline` 在动手前把主机上全部容器、镜像、卷、网络、构建器和带前缀的防火墙规则拍成快照；`cleanup` 逐项删除后再拍一次，逐项 diff，只要有任何带前缀的对象残留就以非零码退出。diff 同时把窗口期内**别人**做的改动单列为「无关变化」供参考——共享主机上别的服务随时会进出，这些不算你的残留。

## 用法

两个文件配合：`ephemeral-server.sh` 在你本机（Linux / WSL / 沙箱）运行，负责组装镜像内容、上传、远程驱动和前后比对；`wt-remote.ps1` 被上传到主机的暂存目录，是唯一在主机上执行的东西（PowerShell 5.1 兼容，纯 ASCII）。

```bash
export WT_EP_HOST=com@host            # ssh 目标：Windows + Docker Desktop（Linux 容器）
export WT_EP_HOST_IP=192.168.5.x      # 设备要连的地址
export WT_EP_CERT=... WT_EP_KEY=...   # SAN 覆盖该地址的 TLS 证书/私钥
export WT_EP_PREFIX=wt-<你的名字>      # 必须匹配 ^wt-[a-z0-9][a-z0-9-]{1,40}$
export WT_EP_DEVICE=<设备 id>          # 需要验 503 时才加
# 密码登录时（密码不出现在命令行上）：
export WT_EP_ASKPASS=/path/askpass.sh
export WT_EP_SSH_OPTS="-o PubkeyAuthentication=no -o PreferredAuthentications=keyboard-interactive,password"

bash infra/ephemeral/ephemeral-server.sh rootfs     # 可选：本地自测，只列出镜像内容
bash infra/ephemeral/ephemeral-server.sh baseline   # 动手前
bash infra/ephemeral/ephemeral-server.sh deploy > private.out   # stdout 含 ADMIN_TOKEN=/APPROVER_TOKEN=，务必落到私有文件
bash infra/ephemeral/ephemeral-server.sh status
bash infra/ephemeral/ephemeral-server.sh cleanup    # 用完必跑；非零码 = 有残留
```

`deploy` 默认取 `local-private/build/wtos-linux-amd64-<rev>`（有 `.sha256` 旁证文件时校验），镜像标签是仓库的短 sha；重跑是安全的（导入和启动幂等），但**每次都会签发新令牌**。设备侧照常 `POST /api/v1/admin/pairing-codes` 取配对码。

Windows 默认拦截发到 Docker Desktop 发布端口的入站连接，所以从别的机器探活会超时。需要时显式打开，且只放行指定来源：

```bash
export WT_EP_OPEN_PORT_FOR="<设备 IP>,<你这台机器的局域网 IP>"   # 加一条 tcp/$WT_EP_PORT 入站规则，Private+Domain
```

这条规则需要提升权限的 ssh 会话；`cleanup` 会删掉它，`baseline` 会把它计入带前缀的快照。

## 设备侧

Android lab 包只信任构建期注入的那台主机和 `res/raw/ca_lab.crt` 这一个 CA。换主机要重新构建 APK（`-PworktoolLabHost=<新地址>`）。lab CA 的私钥不在仓库里；拿不到时可以为这次验收单独签一套临时 CA，构建时临时替换 `android/app/src/labDebug/res/raw/ca_lab.crt`、构建后立刻 `git checkout` 还原并核对哈希。验收结束设备要换回原主机的 APK 并重新配对——不要用 `pm clear`，那会清掉设备身份种子。

## 自测记录（2026-11-25）

本地：`pwsh` 7.4 做语法解析（0 错误），并用假的 `docker` 垫片把基线、导入幂等、签发、启动、状态、清理、重复清理、非法前缀拒绝跑了一遍；`rootfs` 动作对真实的二进制、证书和 admin UI 跑通。真机（Windows 11 + Docker Desktop 29.9，PowerShell 5.1）：`import` 后元数据断言通过，`cleanup` 一次成功，独立复核容器/镜像/卷/网络/防火墙规则/端口监听/暂存目录全部为 0，且对照项（别人的容器与规则）计数非零。未在真机验证的路径：非提升权限会话下加防火墙规则（预期报明确错误）。

已知限制：远程脚本按 PowerShell 5.1 的引号规则写（`\"` 传字面双引号），只在这个版本上验证过；`-like` 是整串匹配，脚本里一律用 `Contains` / `SimpleMatch`。

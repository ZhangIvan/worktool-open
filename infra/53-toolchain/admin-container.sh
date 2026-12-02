#!/usr/bin/env bash
# admin-container.sh -- 在 192.168.5.53 的 docker 容器里跑管理台（admin-next）的依赖安装/类型检查/单测/构建/动作 E2E。
# 本机 Windows 与会话沙箱都不装 node_modules/Chromium（所有者裁定：工具链只在 .53 容器）。
#
#   bash infra/53-toolchain/admin-container.sh npm  [npm 脚本…]        # 同步源码 → npm ci → 依次跑脚本（缺省 typecheck typecheck:test test:unit build）
#   bash infra/53-toolchain/admin-container.sh e2e  [run-name]         # 用 playwright 镜像跑 test/e2e/admin-next/run-admin-actions-e2e.sh（生产服务端二进制 + 回环明文）
#                                                                           # 环境变量 WT_E2E_SCRIPT=<xxx.mjs> 指定要跑的脚本（缺省 admin-actions-e2e.mjs）
#   bash infra/53-toolchain/admin-container.sh server-bin [tar.gz]      # 把 Linux 服务端候选包解到前缀（e2e 用；缺省 AI-Workspace 的 5b4fb5b 包）
#   bash infra/53-toolchain/admin-container.sh shell                    # 进 node 容器交互（调试）
#   bash infra/53-toolchain/admin-container.sh --cleanup               # 删容器与前缀
#
# 环境变量：WT_SSH_HOST(默认 friend@192.168.5.53)  WT_SSH_KEY(默认 <repo>/local-private/keys/ssh/wt_53)
#          WT_PFX(默认 /dev/shm/wtclaude-admin)  WT_SERVER_TGZ(Linux 服务端候选包路径)
# 产物：前缀/src/admin-next/dist（构建）、前缀/e2e/<run>/（证据：evidence-e2e-admin-actions.json、server.log）
# 注意：/dev/shm 是内存盘（共享），npm 缓存/构建产物都在前缀里，用完 --cleanup；不拉新镜像（镜像主机已有）。
set -euo pipefail
# /sessions 盘常年满且被所有会话共享：临时文件一律走 /tmp（根盘）而不是继承的 TMPDIR
export TMPDIR=/tmp
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
HOST="${WT_SSH_HOST:-friend@192.168.5.53}"
KEY="${WT_SSH_KEY:-$REPO/local-private/keys/ssh/wt_53}"
PFX="${WT_PFX:-/dev/shm/wtclaude-admin}"
SSH=(ssh -i "$KEY" -o BatchMode=yes -o ConnectTimeout=15 "$HOST")
NODE_IMAGE="node:22-bookworm"
PW_IMAGE="mcr.microsoft.com/playwright:v1.55.0-noble"
DEFAULT_TGZ="/sessions/wonderful-zen-ride/mnt/AI-Workspace/worktool-open/deliverables/2026-12-01-internal-candidate/5b4fb5b/worktool-open-server-5b4fb5b-linux-amd64.tar.gz"
# 容器内以登录用户身份跑（产物归 friend）；HOME/npm 缓存/TMPDIR 都在前缀，不碰根盘
if [[ "${1:-}" == "--cleanup" ]]; then
  "${SSH[@]}" "docker rm -f ${PFX##*/}-run >/dev/null 2>&1 || true; rm -rf '$PFX' 2>/dev/null; [ -e '$PFX' ] && echo 'cleanup FAILED' || echo cleaned: $PFX"
  exit 0
fi

sync_source() {
  "${SSH[@]}" "mkdir -p '$PFX'/src '$PFX'/gh '$PFX'/e2e"
  tar -C "$REPO" --exclude='admin-next/node_modules' --exclude='admin-next/dist' --exclude='admin-next/tsconfig.tsbuildinfo' \
      --exclude='test/e2e/admin-next/__pycache__' -cf - admin-next test/e2e/admin-next protocol docs/calib \
    | "${SSH[@]}" "tar -x -C '$PFX'/src"
}

# 把一段容器内脚本写成文件推到前缀，容器里 `bash /run/inner.sh`，避开多层引号转义
push_inner() { # $1=本地临时文件内容(stdin)  $2=远端文件名
  local tmp; tmp="$(mktemp)"; cat > "$tmp"
  scp -q -i "$KEY" "$tmp" "$HOST:$PFX/$2"; rm -f "$tmp"
}

case "${1:-}" in
  server-bin)
    TGZ="${2:-$DEFAULT_TGZ}"
    [[ -f "$TGZ" ]] || { echo "FATAL: server tarball not found: $TGZ"; exit 2; }
    "${SSH[@]}" "mkdir -p '$PFX/src'"
    scp -q -i "$KEY" "$TGZ" "$HOST:$PFX/src/server.tgz"
    "${SSH[@]}" "cd '$PFX/src' && rm -rf bin && mkdir bin && tar -xzf server.tgz -C bin && chmod +x bin/*/worktool-open-server && ls bin/*/worktool-open-server"
    ;;
  npm)
    shift
    SCRIPTS=("$@"); [[ ${#SCRIPTS[@]} -gt 0 ]] || SCRIPTS=(typecheck typecheck:test test:unit build)
    sync_source
    { echo "set -e"; echo 'npm ci --no-audit --no-fund --prefer-offline 2>&1 | tail -3';
      for s in "${SCRIPTS[@]}"; do echo "echo '### npm run $s'"; echo "npm run $s"; done
      echo "echo NPM_ALL_OK"; } | push_inner - gh/inner-npm.sh
    "${SSH[@]}" "docker rm -f ${PFX##*/}-run >/dev/null 2>&1; rm -f '$PFX'/npm.rc; docker run --name ${PFX##*/}-run --user \$(id -u):\$(id -g) --cpus 4 --memory 6g \
      -v '$PFX'/src:/src -v '$PFX'/gh:/gh -e HOME=/gh -e npm_config_cache=/gh/npm-cache -e LANG=C.UTF-8 -w /src/admin-next $NODE_IMAGE \
      bash -c 'bash /gh/inner-npm.sh > /gh/npm.log 2>&1; echo \$? > /gh/npm.rc'"
    for _ in $(seq 1 80); do r="$("${SSH[@]}" "cat '$PFX'/gh/npm.rc 2>/dev/null || true")"; [[ -n "$r" ]] && break; sleep 5; done
    "${SSH[@]}" "echo rc=\$(cat '$PFX'/gh/npm.rc); grep -E '^###|Tests |Test Files|error TS|Error|FAIL|NPM_ALL_OK|built in' '$PFX'/gh/npm.log | tail -16"
    ;;
  e2e)
    NAME="${2:-run}"; E2E_SCRIPT="${WT_E2E_SCRIPT:-admin-actions-e2e.mjs}"
    sync_source
    "${SSH[@]}" "ls '$PFX'/src/bin/*/worktool-open-server >/dev/null 2>&1 || { echo 'FATAL: no server binary; run server-bin first'; exit 2; }"
    # 每次运行全新 work/out（上次调试跑留下的库会让队列多出旧指令）
    "${SSH[@]}" "rm -rf '$PFX'/e2e/$NAME; mkdir -p '$PFX'/e2e/$NAME/pw '$PFX'/e2e/$NAME/work '$PFX'/e2e/$NAME/out"
    { echo 'set -e'
      echo 'mkdir -p /gh/pw && cd /gh/pw && ([ -d node_modules/playwright ] || { npm init -y >/dev/null; npm i --no-audit --no-fund playwright@1.55.0 2>&1 | tail -1; }) && rm -rf /run/pw && cp -r /gh/pw /run/pw'
      echo "WT_E2E_SCRIPT=$E2E_SCRIPT bash /src/test/e2e/admin-next/run-admin-actions-e2e.sh /src \"\$(ls /src/bin/*/worktool-open-server | head -1)\" /run/pw /run/work /run/out > /run/e2e.log 2>&1"
      echo "echo \$? > /run/rc"; } | push_inner - "e2e/$NAME/inner.sh"
    "${SSH[@]}" "docker rm -f ${PFX##*/}-run >/dev/null 2>&1; mkdir -p '$PFX'/e2e/$NAME/pw '$PFX'/e2e/$NAME/work '$PFX'/e2e/$NAME/out; rm -f '$PFX'/e2e/$NAME/rc; \
      docker run -d --name ${PFX##*/}-run --user \$(id -u):\$(id -g) --cpus 4 --memory 6g \
      -v '$PFX'/src:/src -v '$PFX'/gh:/gh -v '$PFX'/e2e/$NAME:/run -e HOME=/gh -e npm_config_cache=/gh/npm-cache -e LANG=C.UTF-8 -e TMPDIR=/run/work \
      -w /src $PW_IMAGE bash -c 'bash /run/inner.sh > /run/inner.log 2>&1; echo \$? > /run/rc'"
    for _ in $(seq 1 100); do r="$("${SSH[@]}" "cat '$PFX'/e2e/$NAME/rc 2>/dev/null || true")"; [[ -n "$r" ]] && break; sleep 5; done
    "${SSH[@]}" "echo rc=\$(cat '$PFX'/e2e/$NAME/rc); tail -4 '$PFX'/e2e/$NAME/inner.log 2>/dev/null; tail -5 '$PFX'/e2e/$NAME/e2e.log 2>/dev/null; ls '$PFX'/e2e/$NAME/out | head -5"
    ;;
  shell)
    sync_source
    "${SSH[@]}" "docker rm -f ${PFX##*/}-run >/dev/null 2>&1; docker run -it --rm --user \$(id -u):\$(id -g) -v '$PFX'/src:/src -v '$PFX'/gh:/gh -e HOME=/gh -e npm_config_cache=/gh/npm-cache -w /src/admin-next $NODE_IMAGE bash"
    ;;
  *) echo "usage: $0 npm [scripts…] | e2e [name] | server-bin [tgz] | shell | --cleanup"; exit 2 ;;
esac

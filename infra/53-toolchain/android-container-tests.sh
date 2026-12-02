#!/usr/bin/env bash
# android-container-tests.sh -- 在 192.168.5.53 的 docker 容器里跑 Android/Gradle 任务（本机 Windows 与会话沙箱都不装工具链）。
#
#   bash infra/53-toolchain/android-container-tests.sh <run-name> -- <gradle 任务及选项…>
#   例：bash infra/53-toolchain/android-container-tests.sh final -- :feature:executor:testDebugUnitTest --rerun
#
# 做什么：
#   1. 把当前工作树的 android/（排除 build/.gradle/local.properties）与 protocol/、docs/calib（测试要读的冻结夹具）推到
#      .53 的 /dev/shm/<prefix>/src（tmpfs，不碰根盘；根盘常年 100%）；
#   2. 首次使用时从 dl.google.com 下载 Linux 版 build-tools 34.0.0 + platform-34 到 /dev/shm/<prefix>/sdk（按仓库 XML 校验 sha1）；
#   3. 用主机上已有的 eclipse-temurin:17-jdk 镜像起一个容器（--cpus 4 --memory 6g，detached，名字 <prefix>-run），
#      GRADLE_USER_HOME 指到 /dev/shm/<prefix>/gradle-home，执行 gradlew；日志与退出码写回同一目录；
#   4. 轮询到结束，打印编译错误 / 失败用例 / 各模块 JUnit XML 原始统计（别信 UP-TO-DATE，看 newest 时间戳）。
#
# 环境变量：
#   WT_SSH_HOST  默认 friend@192.168.5.53      WT_SSH_KEY  默认 <repo>/local-private/keys/ssh/wt_53
#   WT_PFX       默认 /dev/shm/wtclaude-toolchain（单一前缀；收尾用 --cleanup 删除前缀与容器，零残留）
#   --cleanup    只做清理：删容器、删前缀，并对照基线核对 docker ps -a / images 计数无新增
#
# 注意：/dev/shm 是内存盘（31G，共享），Gradle 缓存约 1.5G + SDK 0.3G；用完即清。镜像不新拉（主机已有 temurin 17）。
set -euo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
HOST="${WT_SSH_HOST:-friend@192.168.5.53}"
KEY="${WT_SSH_KEY:-$REPO/local-private/keys/ssh/wt_53}"
PFX="${WT_PFX:-/dev/shm/wtclaude-toolchain}"
SSH=(ssh -i "$KEY" -o BatchMode=yes -o ConnectTimeout=15 "$HOST")

if [[ "${1:-}" == "--cleanup" ]]; then
  # 容器以登录用户身份运行（见下），前缀内文件都归当前用户；若历史残留有 root 属主文件，用容器 root 兜底删一次。
  "${SSH[@]}" "docker rm -f ${PFX##*/}-run wtclaude-511-run >/dev/null 2>&1 || true; rm -rf '$PFX' /dev/shm/wtclaude-511 2>/dev/null; \
    if [ -e '$PFX' ]; then docker run --rm -v ${PFX%/*}:/shm eclipse-temurin:17-jdk bash -c 'rm -rf /shm/${PFX##*/}' >/dev/null; fi; \
    [ -e '$PFX' ] && echo 'cleanup FAILED: '$PFX || echo cleaned: $PFX; \
    echo \"wtclaude containers: \$(docker ps -a --format '{{.Names}}' | grep -c '${PFX##*/}' || true)\""
  exit 0
fi

NAME="${1:?run name}"; shift
[[ "${1:-}" == "--" ]] && shift
TASKS=("$@")

# 1) 源码：工作树 android/（含未提交改动）+ 冻结夹具目录（protocol/、docs/calib；幂等覆盖）
tar -C "$REPO" --exclude='android/*/build' --exclude='android/build' --exclude='android/.gradle' \
    --exclude='android/local.properties' --exclude='android/.kotlin' -cf - android \
  | "${SSH[@]}" "mkdir -p '$PFX'/src '$PFX'/gradle-home '$PFX'/sdk '$PFX'/logs && tar -x -C '$PFX'/src"
git -C "$REPO" archive HEAD protocol docs/calib | "${SSH[@]}" "tar -x -C '$PFX'/src"
# Gradle 分发包：wrapper 自带的 10s 网络超时对 services.gradle.org 偶发不够 → 宿主 curl 带重试下到前缀并校验官方 sha256，
# wrapper 改指本地 file URL（每次同步源码后都要重写，因为 tar 覆盖回了原文件）。
"${SSH[@]}" bash -s <<EOS
set -e
cd '$PFX/gradle-home'
if [ ! -s gradle-dist.zip ]; then
  ver=\$(sed -nE 's/^distributionUrl=.*gradle-([0-9.]+)-bin\.zip.*/\1/p' '$PFX'/src/android/gradle/wrapper/gradle-wrapper.properties)
  for i in 1 2 3 4; do curl -sS --fail -L --connect-timeout 20 --http1.1 -C - -o gradle-dist.zip "https://services.gradle.org/distributions/gradle-\$ver-bin.zip" && break; sleep 5; done
  curl -sS --fail -L --connect-timeout 20 -o gradle-dist.zip.sha256 "https://services.gradle.org/distributions/gradle-\$ver-bin.zip.sha256" || true
  if [ -s gradle-dist.zip.sha256 ]; then echo "\$(tr -d ' \n\r' < gradle-dist.zip.sha256)  gradle-dist.zip" | sha256sum -c -; fi
fi
sed -i -E 's#^distributionUrl=.*#distributionUrl=file\\:///gh/gradle-dist.zip#' '$PFX'/src/android/gradle/wrapper/gradle-wrapper.properties
grep -q 'distributionUrl=file.*gradle-dist.zip' '$PFX'/src/android/gradle/wrapper/gradle-wrapper.properties || { echo "wrapper rewrite failed"; exit 1; }
EOS

# 2) SDK（首次）
"${SSH[@]}" bash -s <<EOS
set -e
cd '$PFX/sdk'
if [[ ! -x build-tools/34.0.0/aapt2 || ! -f platforms/android-34/android.jar ]]; then
  mkdir -p build-tools platforms licenses tmp
  echo d56f5187479451eabf01fb78af6dfcb131a6481e > licenses/android-sdk-license
  echo 24333f8a63b6825ea9c5514f83c2829b004d1fee > licenses/android-sdk-preview-license
  cd tmp
  for u in build-tools_r34-linux.zip platform-34-ext7_r03.zip; do
    for i in 1 2 3; do curl -sS --fail -L --connect-timeout 15 --http1.1 -C - -o "\$u" "https://dl.google.com/android/repository/\$u" && break; sleep 3; done
  done
  # 校验值来自 dl.google.com/android/repository/repository2-3.xml（sha1）
  echo "d6d58e0c6925a9e4d9a541e84cd1f405c2f9d2a9  build-tools_r34-linux.zip" | sha1sum -c -
  echo "1f2e9478d6a7601425ceaa553311dc43191f103d  platform-34-ext7_r03.zip" | sha1sum -c -
  unzip -q -o build-tools_r34-linux.zip -d bt; unzip -q -o platform-34-ext7_r03.zip -d pf
  rm -rf ../build-tools/34.0.0 ../platforms/android-34
  mv "bt/\$(ls bt | head -1)" ../build-tools/34.0.0; mv "pf/\$(ls pf | head -1)" ../platforms/android-34
  rm -rf tmp
  echo "sdk ready"
fi
printf 'sdk.dir=/sdk\n' > '$PFX'/src/android/local.properties
EOS

# 3) 起容器（以登录用户身份运行：bind-mount 里产出的文件归 friend，收尾 --cleanup 才删得掉；HOME 指到前缀内）
"${SSH[@]}" "docker rm -f ${PFX##*/}-run >/dev/null 2>&1 || true; rm -f '$PFX'/gradle-home/run-$NAME.rc; mkdir -p '$PFX'/gradle-home/home; \
  docker run -d --name ${PFX##*/}-run --user \$(id -u):\$(id -g) --cpus 4 --memory 6g \
    -v '$PFX'/src:/src -v '$PFX'/gradle-home:/gh -v '$PFX'/sdk:/sdk \
    -e HOME=/gh/home -e GRADLE_USER_HOME=/gh -e ANDROID_HOME=/sdk -e ANDROID_SDK_ROOT=/sdk -e LANG=C.UTF-8 -w /src/android eclipse-temurin:17-jdk \
    bash -c \"./gradlew --no-daemon --console=plain ${TASKS[*]} > /gh/run-$NAME.log 2>&1; echo \\\$? > /gh/run-$NAME.rc\" >/dev/null && echo started"

# 4) 轮询 + 汇总
for _ in $(seq 1 60); do
  rc="$("${SSH[@]}" "cat '$PFX'/gradle-home/run-$NAME.rc 2>/dev/null || true")"
  [[ -n "$rc" ]] && break
  sleep 15
done
"${SSH[@]}" bash -s <<EOS
PFX='$PFX'; NAME='$NAME'
echo "rc=\$(cat \$PFX/gradle-home/run-\$NAME.rc 2>/dev/null || echo TIMEOUT)"
grep -E '^e: |Task :[a-z:-]+:test[A-Za-z]*UnitTest|BUILD|tests completed' \$PFX/gradle-home/run-\$NAME.log | head -30
grep -E 'FAILED\$' \$PFX/gradle-home/run-\$NAME.log | sed -E 's/^[^>]*> //' | head -30
python3 - <<PY
import glob,xml.etree.ElementTree as ET,os,time
for d in sorted(glob.glob('\$PFX/src/android/**/build/test-results/*UnitTest/', recursive=True)):
    t=f=e=s=0;n=0;newest=0
    for p in glob.glob(d+'*.xml'):
        r=ET.parse(p).getroot(); t+=int(r.get('tests',0)); f+=int(r.get('failures',0)); e+=int(r.get('errors',0)); s+=int(r.get('skipped',0)); n+=1; newest=max(newest,os.path.getmtime(p))
    if n: print('%-70s xml=%d tests=%d failures=%d errors=%d skipped=%d newest=%s'%(d.replace('\$PFX/src/android/',''),n,t,f,e,s,time.strftime('%H:%M:%S',time.localtime(newest))))
PY
EOS

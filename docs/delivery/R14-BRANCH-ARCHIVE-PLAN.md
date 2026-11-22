# R14 — 分支归档计划(184 条;只产清单,删除由所有者执行)

- 日期:2026-11-22。原则:**保留证据链相关的 11-17~11-21 分支与其 main-before 快照;其余全部打 `archive/<名>` 标签后删除**(标签保留全部可达历史,删除只是清命名空间)。

## 保留名单(不删)

```
zcode/main                    # 集成线(当前 HEAD 所在)
main                          # 冻结基线(D2 处置:建议快进合并 zcode/main 或显式弃用,由所有者定)
audit/calendar-date-validation
codex/503-android-assist-20261109
codex/503-combined-candidate-20261110
codex/503-cross-review-20261110
codex/503-durable-20261109
codex/503-retention-runtime-20261109
codex/503-window-diagnostics-20261110
codex/503-window-settle-20261109
codex/acceptance-prep-20261110
codex/production-closure-20261119
codex/release-closure-20261112
codex/release-closure-20261119
codex/main-before-release-closure-20261119
codex/main-before-release-readiness-review-20261119
```
(其余 `codex/main-before-*` 快照:因对应候选分支保留在列,快照可归档;保守起见也可与上列同留,由所有者勾选。)

## 归档命令清单(所有者复核后执行;zcode/Claude 不执行删除)

```bash
# 1. 生成保留名单文件白名单外的所有本地分支 → 打标签
git branch --format '%(refname:short)' | grep -vxFf keep-branches.txt | while read b; do
  git tag "archive/$b" "$b" && git branch -D "$b"
done
# 2. (可选)远端同名分支同理:git push origin --delete <branch>(逐条人工确认)
# 3. keep-branches.txt = 上文"保留名单"逐行
```

## 统计

- 本地分支总数:184(含 zcode/main 与 main)
- 保留:16 条(+2 可选快照)
- 归档:约 168 条

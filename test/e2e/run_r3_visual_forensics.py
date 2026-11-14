# -*- coding: utf-8 -*-
"""WAVE4-L1 视觉判官取证脚本（R3 V2 轮扩展：全路由覆盖 + 禁用态遮罩面）。

对 V2 UI 做 Playwright 双断点（1440/375）全页截图 + DOM 计量采集：
  S1 tasks-batches 路由全五态（normal/narrow/empty/loading/error）
     + batch 详情（claim 对账卡 detail-recon / closed 投影 detail-closed）
  S2 settings config 三态卡 + reconcile 确认弹层
  S3 int-api token 面板（签发表单 + 列表 scope/有效期列）
  S4 U02 stale 呈现（home 保留箱 / obs-execlogs 保留详情 / audit stale 槽）
  S5 X11 组合模式降级提示横幅（M3 实例 scope 定制 400 ISSUE_PARAMS_UNSUPPORTED）
  S6 W4L1 全路由补面（R3 轮未覆盖的 12 路由 × 双断点）——判官六类计量扩为
     「全 19+1 路由」，配合 tokens v2 对比度硬门（P99≥4.5 全站 0 例外）
  B* Q1 基线页（devices / tasks-history / home）同实例对照——供像素审计⑤
     「新段与 Q1 基线页 tokens 一致性（同站孤例检测）」取同跑基线。
  D2 实例（B）：obs-messages / capture-approvals 需 -enable-query-retention
     -enable-message-observations 运行时（与 w2h 同款：先启建表→停→播种→重启）。

纪律（与 w2h/wq2/run_module_e2e 同源）：
  - 全新隔离实例（全新 SQLite + 合成 seed；随机回环端口；自有子进程；
    绝不触真实设备/外网），BuildRevision 注入构建（裸 go build revision=unknown
    会使 server-version 呈现失真——教训在案）。
  - 复用 wq2 的 V2 新面种子（seed_supplement/seed_supplement_v2）与 w2h 的
    实例基建（seed_main/seed_d2/run_token/start_server/wait_ready/free_port），
    不复制副本语义；本脚本只新增「取证段编排 + DOM 计量 + 工件自检」。
  - 失败即抛（Python 版 set -euo pipefail 对应物）：任何计划内截图缺失/
    空文件/清单不合法 → 非零退出，不做静默退化。
  - 本脚本只取证不判定；判定在 run_r3_pixel_audit.py（判官脚本）。

用法（cwd=仓库根）：
  python -I test/e2e/run_r3_visual_forensics.py --scratch-dir <空目录> \
      [--skip-build]   # 复用 <scratch-dir>/build/ 下已注入构建的二进制
退出码：0=取证完成且工件自检过；1=断言/自检失败；2=环境错误。
"""
import argparse
import hashlib
import json
import os
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import quote

from playwright.sync_api import sync_playwright

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from w2h_admin_layout_acceptance import (  # noqa: E402
    ROBOT_REG, DEV_A, CMD_OK, LOOPBACK_CB, seed_main, seed_d2,
    run_token, start_server, wait_ready, free_port)
from wq2_admin_consistency_matrix import (  # noqa: E402
    BATCH_CLOSED_ID, BATCH_RECON_ID, X11_MODE_FLAGS,
    seed_supplement, seed_supplement_v2, issue_admin_token_with_flags)

REPO = HERE.resolve().parents[1]
WIDE, NARROW = dict(width=1440, height=1000), dict(width=375, height=812)


def reset_scroll(page):
    """截图前把页面滚回顶部（计量归一）：交互步（fill/select_option/click）会按
    Playwright 就地可见性自动滚动，全页截图把 sticky 顶栏拍在滚动位——顶栏下缘线
    量测随交互滚动量漂移（W4 L5b 实测 x11 页 57→80），非页面本身布局差异。
    scrollY=0 与无交互页的取证状态一致；不改变任何页面内容/对比度计量语义。"""
    page.evaluate("window.scrollTo(0, 0)")
    page.wait_for_timeout(80)

# DOM 计量（像素审计②③⑥的 DOM 侧事实源；像素侧在判官脚本复核）：
#  顶栏高度/位置、#content 盒、横向溢出、表格右缘、卡片 padding 阶、字号阶、
#  空/错态插画（.empty/.bigempty::before 盒宽）、stalebox/banner 在位、
#  禁用控件矩形（WCAG 1.4.3 豁免白名单——判官字芯计量按页坐标遮罩）。
DOMAUDIT_JS = """
() => {
  const out = {};
  const doc = document.documentElement;
  out.overflowX = doc.scrollWidth - doc.clientWidth;
  const tb = document.getElementById('topbar');
  if (tb) { const r = tb.getBoundingClientRect();
    out.topbar = {y: Math.round(r.top), h: Math.round(r.height), w: Math.round(r.width)}; }
  const ct = document.getElementById('content');
  if (ct) { const r = ct.getBoundingClientRect();
    out.content = {x: Math.round(r.x), right: Math.round(r.right), w: Math.round(r.width)}; }
  out.tables = Array.from(document.querySelectorAll('main table')).map((t, i) => {
    const r = t.getBoundingClientRect();
    let scrollableAncestor = false, el = t.parentElement;
    while (el && el !== document.body) {
      const ox = getComputedStyle(el).overflowX;
      if (ox === 'auto' || ox === 'scroll') { scrollableAncestor = true; break; }
      el = el.parentElement;
    }
    return {i, right: Math.round(r.right), width: Math.round(r.width),
            rows: t.rows ? t.rows.length : 0, scrollableAncestor};
  });
  // 字号阶 / 卡片内边距阶（设计 token 命中的 DOM 侧采样：可见元素 computed style）
  const fs = {}, pd = {};
  for (const el of document.querySelectorAll('#view *')) {
    const cs = getComputedStyle(el);
    if (cs.display === 'none' || cs.visibility === 'hidden') continue;
    const t = (el.innerText || '').trim();
    if (t) fs[cs.fontSize] = (fs[cs.fontSize] || 0) + t.length;
    if (el.tagName === 'SECTION' && el.className.includes('card')) pd[cs.padding] = 1;
  }
  out.fontScale = Object.keys(fs).sort((a, b) => fs[b] - fs[a]);
  out.cardPaddings = Object.keys(pd);
  // 空/错/加载态插画在位（纯 CSS ::before 图形——宽≥40px 视为插画盒绘制）
  out.illus = Array.from(document.querySelectorAll('.empty, .bigempty')).map(el => {
    const before = getComputedStyle(el, ':before');
    return {cls: el.className, w: before.width, h: before.height,
            drawn: parseFloat(before.width) >= 40 && before.content !== 'none'};
  });
  out.staleboxes = Array.from(document.querySelectorAll('.stalebox')).map(el => el.innerText.slice(0, 80));
  const banner = document.getElementById('banner');
  out.banner = banner ? {shown: banner.style.display !== 'none' && banner.textContent.trim() !== '',
                         text: banner.textContent.trim().slice(0, 120)} : null;
  const modal = document.getElementById('modal');
  out.modalOpen = modal ? getComputedStyle(modal).display !== 'none' : false;
  // W4L1 对比度硬门豁免面：禁用控件矩形（页面绝对坐标；全页截图与视口截图同系）
  out.disabledRects = Array.from(document.querySelectorAll(
      'button:disabled, input:disabled, select:disabled, textarea:disabled')).map(el => {
    const r = el.getBoundingClientRect();
    return [Math.round(r.x + window.scrollX), Math.round(r.y + window.scrollY),
            Math.round(r.width), Math.round(r.height)];
  });
  // W4L1 字芯锚定面：真实文本节点行盒矩形（Range.getClientRects，页面绝对坐标）。
  // 判官字芯计量只对「单元中心落在文本行盒内」的单元计量——图标描边/控件边框
  // 弧线/复选框/插画等非文字对象不入 1.4.3 文字分布（它们属 1.4.11 3:1 口径，
  // 由 cr_calc 实心对计算覆盖）。占位符与 input value 非文本节点，不入像素门
  //（占位/输入值前景由实心对计算覆盖：n8@n4=5.87 等）。
  out.textRects = [];
  out.textRectsCapped = false;  // 6000 行盒封顶即 flag——判官 fail-closed 拒判，不静默截断
  try {
    const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
    while (walker.nextNode()) {
      const t = walker.currentNode;
      if (!t.textContent.trim()) continue;
      const el = t.parentElement;
      if (!el) continue;
      const cs = getComputedStyle(el);
      if (cs.display === 'none' || cs.visibility === 'hidden' || +cs.opacity === 0) continue;
      const range = document.createRange();
      range.selectNodeContents(t);
      for (const r of range.getClientRects()) {
        if (r.width < 2 || r.height < 2) continue;
        if (out.textRects.length >= 6000) { out.textRectsCapped = true; break; }
        out.textRects.push([r.x + window.scrollX, r.y + window.scrollY, r.width, r.height]);
      }
      if (out.textRectsCapped) break;
    }
  } catch (e) { out.textRects = null; }
  return out;
}
"""


class EnvError(RuntimeError):
    pass


def build_server(repo, out, revision, build_dir):
    """BuildRevision 注入构建（run_module_e2e.build_server 同款；替换旧二进制）。"""
    out = Path(out)
    if out.exists():
        out.unlink()  # 仅替换本 scratch 构建目录内旧产物，不触他处文件
    build_dir.mkdir(parents=True, exist_ok=True)
    build_time = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    ldflags = (f"-X cn.worktool.open/server/internal/admin.BuildVersion=r3-visual "
               f"-X cn.worktool.open/server/internal/admin.BuildRevision={revision} "
               f"-X cn.worktool.open/server/internal/admin.BuildTime={build_time}")
    cmd = ["go", "build", "-C", str(repo / "server"), "-o", str(out),
           "-ldflags", ldflags, "./cmd/server"]
    r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", timeout=600)
    if r.returncode != 0 or not out.exists():
        raise EnvError("go build 失败:\n" + r.stdout + "\n" + r.stderr)
    return {"path": str(out), "sha256": hashlib.sha256(out.read_bytes()).hexdigest(),
            "revision": revision, "buildTime": build_time}


# ---------------- 取证段定义 ----------------
# kind: plain=直开页 | modal=plain+点按钮开弹层 | loading=3s 延迟真加载态 |
#       error=abort 管理 API | stale=保留箱探针（revisit/refresh 二选一） |
#       x11=X11 组合实例降级横幅 | empty=空库实例直开
# markers 命中即记 ok（未命中不中断——取证如实采集，判官裁定）。
SHOTS = [
    # ---- S1 tasks-batches 五态 + 详情 ----
    dict(seg="S1", key="tasks-batches--normal", kind="plain", base="A", vp=WIDE,
         route="/tasks-batches", main="#bt-list-body",
         markers=["WQ2 批次·全终态投影", "已关闭（全部行终态）"]),
    dict(seg="S1", key="tasks-batches--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/tasks-batches", main="#bt-list-body",
         markers=["WQ2 批次·全终态投影"]),
    dict(seg="S1", key="tasks-batches--empty", kind="empty", vp=WIDE,
         route="/tasks-batches", main="#bt-list-body", markers=["尚无批次"]),
    dict(seg="S1", key="tasks-batches--empty-narrow-375", kind="empty", vp=NARROW,
         route="/tasks-batches", main="#bt-list-body", markers=["尚无批次"]),
    dict(seg="S1", key="tasks-batches--loading", kind="loading", vp=WIDE,
         route="/tasks-batches", main="#bt-list-body", markers=["加载中"]),
    dict(seg="S1", key="tasks-batches--error", kind="error", vp=WIDE,
         route="/tasks-batches", main="#bt-list-body",
         markers=["加载失败", "请求失败", "请求超时"]),
    dict(seg="S1", key="batch-detail-recon--normal", kind="plain", base="A", vp=WIDE,
         route="/tasks-batches?id=" + BATCH_RECON_ID, main="#bt-det-body",
         markers=["需人工对账 1 行", "提交中（门内）", "未提交（草稿）"]),
    dict(seg="S1", key="batch-detail-recon--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/tasks-batches?id=" + BATCH_RECON_ID, main="#bt-det-body",
         markers=["需人工对账 1 行"]),
    dict(seg="S1", key="batch-detail-closed--normal", kind="plain", base="A", vp=WIDE,
         route="/tasks-batches?id=" + BATCH_CLOSED_ID, main="#bt-det-body",
         markers=["已关闭（全部行终态）"]),
    # ---- S2 settings 三态卡 + reconcile 弹层 ----
    dict(seg="S2", key="settings-cfgstates--normal", kind="plain", base="A", vp=WIDE,
         route="/settings", main="#cfg-states",
         markers=["desired", "pending", "applied", "guard"]),
    dict(seg="S2", key="settings-cfgstates--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/settings", main="#cfg-states", markers=["desired", "pending"]),
    dict(seg="S2", key="settings-reconcile-modal--normal", kind="modal", base="A", vp=WIDE,
         route="/settings", main="#cfg-states", markers=["desired"],
         open="[data-cfgr='guard']", modal_markers=["按当前 desired 版本重放"]),
    dict(seg="S2", key="settings-reconcile-modal--narrow-375", kind="modal", base="A", vp=NARROW,
         route="/settings", main="#cfg-states", markers=["desired"],
         open="[data-cfgr='guard']", modal_markers=["按当前 desired 版本重放"]),
    # ---- S3 token 面板（签发表单 + scope/有效期列）----
    dict(seg="S3", key="int-api-tokens--normal", kind="plain", base="A", vp=WIDE,
         route="/int-api", main="#tk-body",
         markers=["readonly", "已到期", "有效期至"]),
    dict(seg="S3", key="int-api-tokens--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/int-api", main="#tk-body", markers=["readonly", "有效期至"]),
    dict(seg="S3", key="int-api-tokens--empty", kind="empty", vp=WIDE,
         route="/int-api", main="#tk-body", markers=["admin（管理面）"]),
    # ---- S4 U02 stale 呈现三槽 ----
    dict(seg="S4", key="u02-stale-home--normal", kind="stale", base="A", vp=WIDE,
         route="/home", main="#hm-recent", revisit="/audit",
         stale_markers=["数据可能已过期", "已保留最近一次成功数据"]),
    dict(seg="S4", key="u02-stale-home--narrow-375", kind="stale", base="A", vp=NARROW,
         route="/home", main="#hm-recent", revisit="/audit",
         stale_markers=["数据可能已过期", "已保留最近一次成功数据"]),
    dict(seg="S4", key="u02-stale-execlogs--normal", kind="stale", base="A", vp=WIDE,
         route="/obs-execlogs", main="#el-body", refresh="#el-refresh",
         stale_markers=["数据可能已过期", "已保留最近一次成功列表"]),
    dict(seg="S4", key="u02-stale-audit--normal", kind="stale", base="A", vp=WIDE,
         route="/audit", main="#al-body", refresh="#al-refresh",
         stale_markers=["数据可能已过期", "已保留最近一次成功列表"]),
    # ---- S5 X11 组合模式降级横幅 ----
    dict(seg="S5", key="x11-degrade-banner--normal", kind="x11", vp=WIDE,
         route="/int-api", main="#tk-body", markers=["ISSUE_PARAMS_UNSUPPORTED"]),
    dict(seg="S5", key="x11-degrade-banner--narrow-375", kind="x11", vp=NARROW,
         route="/int-api", main="#tk-body", markers=["ISSUE_PARAMS_UNSUPPORTED"]),
    # ---- S6 W4L1 全路由补面（R3 未覆盖的 12 路由 × 双断点；标记口径=w2h 现值）----
    #  interact=[("fill",sel,val)|("click",sel)|("wait",ms)]——D2 两页需真实查询交互
    dict(seg="S6", key="robots--normal", kind="plain", base="A", vp=WIDE,
         route="/robots", main="#rr-list", markers=[ROBOT_REG]),
    dict(seg="S6", key="robots--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/robots", main="#rr-list", markers=[ROBOT_REG]),
    dict(seg="S6", key="devices-detail--normal", kind="plain", base="A", vp=WIDE,
         route="/devices-detail?id=" + DEV_A, main="#dd-cmds, #dd-body", markers=["合成设备 Alpha"]),
    dict(seg="S6", key="devices-detail--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/devices-detail?id=" + DEV_A, main="#dd-cmds, #dd-body", markers=["合成设备 Alpha"]),
    dict(seg="S6", key="devices-pair--normal", kind="plain", base="A", vp=WIDE,
         route="/devices-pair", main="#pd-digits", markers=["尚未生成"]),
    dict(seg="S6", key="devices-pair--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/devices-pair", main="#pd-digits", markers=["尚未生成"]),
    dict(seg="S6", key="tasks-send--normal", kind="plain", base="A", vp=WIDE,
         route="/tasks-send", main="#send-type", markers=["发送文本"]),
    dict(seg="S6", key="tasks-send--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/tasks-send", main="#send-type", markers=["发送文本"]),
    dict(seg="S6", key="tasks-current--normal", kind="plain", base="A", vp=WIDE,
         route="/tasks-current?id=" + CMD_OK, main="#tc-body", markers=["任务轨迹"]),
    dict(seg="S6", key="tasks-current--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/tasks-current?id=" + CMD_OK, main="#tc-body", markers=["任务轨迹"]),
    dict(seg="S6", key="tasks-queue--normal", kind="plain", base="A", vp=WIDE,
         route="/tasks-queue", main="#queue-body", markers=["待执行 2 条"]),
    dict(seg="S6", key="tasks-queue--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/tasks-queue", main="#queue-body", markers=["待执行 2 条"]),
    dict(seg="S6", key="tasks-approvals--normal", kind="plain", base="A", vp=WIDE,
         route="/tasks-approvals", main="#approvals-body", markers=["w2h-appr"]),
    dict(seg="S6", key="tasks-approvals--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/tasks-approvals", main="#approvals-body", markers=["w2h-appr"]),
    dict(seg="S6", key="tasks-cron--normal", kind="plain", base="A", vp=WIDE,
         route="/tasks-cron", main="#cj-body", markers=["合成定时任务"]),
    dict(seg="S6", key="tasks-cron--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/tasks-cron", main="#cj-body", markers=["合成定时任务"]),
    dict(seg="S6", key="obs-messages--normal", kind="plain", base="B", vp=WIDE,
         route="/obs-messages", main="#mo-panel", markers=["条观察记录"],
         interact=[("fill", "#mo-target", DEV_A), ("click", "#mo-load"), ("wait", 600)]),
    dict(seg="S6", key="obs-messages--narrow-375", kind="plain", base="B", vp=NARROW,
         route="/obs-messages", main="#mo-panel", markers=["条观察记录"],
         interact=[("fill", "#mo-target", DEV_A), ("click", "#mo-load"), ("wait", 600)]),
    dict(seg="S6", key="int-deliveries--normal", kind="plain", base="A", vp=WIDE,
         route="/int-deliveries", main="#cl-body", markers=["w2h-cmd"]),
    dict(seg="S6", key="int-deliveries--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/int-deliveries", main="#cl-body", markers=["w2h-cmd"]),
    dict(seg="S6", key="int-callbacks--normal", kind="plain", base="A", vp=WIDE,
         route="/int-callbacks", main="#cb-groups", markers=[LOOPBACK_CB]),
    dict(seg="S6", key="int-callbacks--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/int-callbacks", main="#cb-groups", markers=[LOOPBACK_CB]),
    dict(seg="S6", key="capture-approvals--normal", kind="plain", base="B", vp=WIDE,
         route="/capture-approvals", main="#ca-panel", markers=["w2h-grant"],
         interact=[("fill", "#ca-target", DEV_A), ("click", "#ca-load"), ("wait", 600)]),
    dict(seg="S6", key="capture-approvals--narrow-375", kind="plain", base="B", vp=NARROW,
         route="/capture-approvals", main="#ca-panel", markers=["w2h-grant"],
         interact=[("fill", "#ca-target", DEV_A), ("click", "#ca-load"), ("wait", 600)]),
    # ---- B* Q1 基线页（同实例同跑对照；判官⑤同站孤例检测的基线组）----
    dict(seg="B1", key="baseline-devices--normal", kind="plain", base="A", vp=WIDE,
         route="/devices", main="#dv-body", markers=["合成设备 Alpha"]),
    dict(seg="B1", key="baseline-devices--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/devices", main="#dv-body", markers=["合成设备 Alpha"]),
    dict(seg="B2", key="baseline-tasks-history--normal", kind="plain", base="A", vp=WIDE,
         route="/tasks-history", main="#commands-body", markers=["w2h-cmd"]),
    dict(seg="B2", key="baseline-tasks-history--narrow-375", kind="plain", base="A", vp=NARROW,
         route="/tasks-history", main="#commands-body", markers=["w2h-cmd"]),
    dict(seg="B3", key="baseline-home--normal", kind="plain", base="A", vp=WIDE,
         route="/home", main="#hm-recent", markers=["w2h-cmd"]),
]


def dom_text(page):
    return page.evaluate("() => document.documentElement.innerText || ''")


def wait_markers(page, markers, timeout=12000):
    deadline = time.monotonic() + timeout / 1000.0
    while time.monotonic() < deadline:
        text = dom_text(page)
        if all(m in text for m in markers):
            return True
        page.wait_for_timeout(200)
    return all(m in dom_text(page) for m in markers)


def main():
    parser = argparse.ArgumentParser(description="WAVE3-R3 视觉取证（双断点全段截图+DOM 计量）")
    parser.add_argument("--scratch-dir", type=Path, required=True,
                        help="本次运行目录（须为空或不存在数据库；构建/DB/日志/截图均在其中）")
    parser.add_argument("--skip-build", action="store_true",
                        help="复用 <scratch-dir>/build/ 下已注入构建的二进制")
    args = parser.parse_args()

    scratch = args.scratch_dir.resolve()
    shots = scratch / "shots"
    for d in (scratch, shots, scratch / "db", scratch / "logs", scratch / "build"):
        d.mkdir(parents=True, exist_ok=True)

    rev = subprocess.run(["git", "rev-parse", "HEAD"], cwd=str(REPO),
                         capture_output=True, text=True, encoding="utf-8")
    if rev.returncode:
        raise EnvError("git rev-parse 失败")
    revision = rev.stdout.strip()
    dirty = subprocess.run(["git", "status", "--porcelain"], cwd=str(REPO),
                           capture_output=True, text=True, encoding="utf-8").stdout
    print(f"[run] revision={revision} dirty={len((dirty or '').splitlines())} entries（含本脚本）")

    binary = scratch / "build" / ("wt-server.exe" if os.name == "nt" else "wt-server")
    if args.skip_build and binary.exists():
        build_info = {"path": str(binary), "revision": revision, "reused": True}
    else:
        build_info = build_server(REPO, binary, revision, scratch / "build")
    print(f"[build] {build_info['path']}")

    # ---- 隔离实例：A=V2 种子（reg 装配）/ B=D2（消息观察+采集审批，w2h 同款
    #      先启建表→停→播种→重启）/ C=空库 / X=X11 组合模式（M3）----
    db_a, db_c, db_x, db_b = (scratch / "db" / n for n in ("seeded.db", "empty.db", "x-combined.db", "d2.db"))
    for p in (db_a, db_c, db_x, db_b):
        if p.exists():
            raise EnvError(f"拒绝复用已存在数据库 {p}；请用全新运行目录")
    admin_ui = str(REPO / "admin")
    reg_flags = ["-admin-ui", admin_ui, "-enable-robot-registry"]
    d2_flags = ["-admin-ui", admin_ui, "-enable-query-retention", "-enable-message-observations",
                "-message-observation-policy", "incoming-text-snapshot-24h-v1",
                "-callback-secret", "w2h-synthetic-callback-secret"]
    tok_a = run_token(binary, db_a, "-issue-admin-token", scratch)
    seed_main(db_a)
    seed_supplement(db_a)
    seed_supplement_v2(db_a)
    tok_c = run_token(binary, db_c, "-issue-admin-token", scratch)
    tok_b = run_token(binary, db_b, "-issue-admin-token", scratch)
    tok_x = issue_admin_token_with_flags(binary, db_x, scratch, X11_MODE_FLAGS["m3"])
    seed_main(db_x)
    seed_supplement(db_x)
    seed_supplement_v2(db_x)

    port_a, port_c, port_x, port_b = free_port(), free_port(), free_port(), free_port()
    proc_a, _, log_a = start_server(binary, db_a, port_a, scratch, scratch / "logs" / "server-a.log", reg_flags)
    proc_c, _, log_c = start_server(binary, db_c, port_c, scratch, scratch / "logs" / "server-c.log", reg_flags)
    proc_x, _, log_x = start_server(binary, db_x, port_x, scratch, scratch / "logs" / "server-x.log",
                                    ["-admin-ui", admin_ui] + X11_MODE_FLAGS["m3"])
    # B（D2）：首启建 D2 表 → 停 → seed_d2 播种 → 重启（w2h 同款两段式）
    proc_b, _, log_b = start_server(binary, db_b, port_b, scratch, scratch / "logs" / "server-b-first.log", d2_flags)
    wait_ready(f"http://127.0.0.1:{port_b}", proc_b, timeout=40)
    proc_b.terminate()
    try:
        proc_b.wait(timeout=15)
    except Exception:
        pass
    log_b.close()
    seed_d2(db_b)
    proc_b, _, log_b = start_server(binary, db_b, port_b, scratch, scratch / "logs" / "server-b.log", d2_flags)
    bases = {"A": f"http://127.0.0.1:{port_a}", "B": f"http://127.0.0.1:{port_b}",
             "C": f"http://127.0.0.1:{port_c}", "X": f"http://127.0.0.1:{port_x}"}
    toks = {"A": tok_a, "B": tok_b, "C": tok_c, "X": tok_x}
    manifest = {"revision": revision, "build": build_info,
                "started": datetime.now(timezone.utc).isoformat(), "shots": {}}

    def artifact_self_check():
        """防复发条款②：计划内截图逐一存在且非空 + 清单合法。"""
        problems = []
        for spec in SHOTS:
            p = shots / (spec["key"] + ".png")
            if not p.exists() or p.stat().st_size == 0:
                problems.append(f"截图缺失/为空: {p.name}")
            elif spec["key"] not in manifest["shots"]:
                problems.append(f"清单缺计量: {spec['key']}")
        (scratch / "manifest.json").write_text(
            json.dumps(manifest, ensure_ascii=False, indent=1), encoding="utf-8")
        json.loads((scratch / "manifest.json").read_text(encoding="utf-8"))
        return problems

    try:
        for proc, base in ((proc_a, bases["A"]), (proc_b, bases["B"]),
                           (proc_c, bases["C"]), (proc_x, bases["X"])):
            wait_ready(base, proc, timeout=40)

        failures = []
        with sync_playwright() as p:
            browser = p.chromium.launch(headless=True)

            def new_ctx(base, token, vp, reduced_motion=False):
                ctx = browser.new_context(viewport=vp, reduced_motion="reduce" if reduced_motion else "no-preference")
                ctx.route("**/*", lambda route_: route_.continue_()
                          if route_.request.url.startswith(base) else route_.abort())
                page = ctx.new_page()
                errors = []
                page.on("pageerror", lambda e: errors.append(str(e)))
                page.on("console", lambda m: errors.append("console." + m.type + ":" + m.text)
                        if m.type == "error" and not m.text.startswith("Failed to load resource") else None)
                page.goto(base + "/admin/#token=" + quote(token, safe=""))
                page.wait_for_function("!location.hash.includes('token=')", timeout=15000)
                return ctx, page, errors

            for spec in SHOTS:
                key, kind, vp = spec["key"], spec["kind"], spec["vp"]
                inst = spec.get("base") or ("C" if kind == "empty" else "X" if kind == "x11" else "A")
                base, token = bases[inst], toks[inst]
                # 有限重试（仅选择器超时类瞬时失败；重试=全新上下文重走全流程，二次
                # 仍败=真失败照记——51+ 页长会话下偶发浏览器/服务瞬时抖动不静默吞）
                attempts = 0
                while True:
                    attempts += 1
                    rec = {"seg": spec["seg"], "kind": kind, "vp": f"{vp['width']}x{vp['height']}",
                           "route": spec["route"], "base": inst, "attempts": attempts}
                    t0 = time.monotonic()
                    ctx = None
                    try:
                        if kind == "loading":
                            # 加载态截图以 reduced_motion 取帧：shimmer/pulse 为装饰动效
                            # （应用自身 @media prefers-reduced-motion 全停），动画相位会
                            # 把渐变带拍进文字行盒（v2-run2 实测 loading P99 3.27 抖动）；
                            # 停动效不改变任何加载态文本/骨架颜色语义。
                            ctx, page, errors = new_ctx(base, token, vp, reduced_motion=True)
                            cdp = ctx.new_cdp_session(page)
                            cdp.send("Network.enable")
                            cdp.send("Network.emulateNetworkConditions", {
                                "offline": False, "latency": 3000,
                                "downloadThroughput": 2000000, "uploadThroughput": 2000000})
                            page.goto(base + "/admin/#" + spec["route"])
                            page.wait_for_selector(spec["main"], state="attached", timeout=20000)
                            page.wait_for_timeout(700)
                            rec["markers_ok"] = wait_markers(page, spec["markers"], timeout=2000)
                            shot_path = shots / (key + ".png")
                            page.screenshot(path=str(shot_path))  # 加载态取视口（非整页）
                            try:
                                cdp.send("Network.emulateNetworkConditions", {
                                    "offline": False, "latency": 0,
                                    "downloadThroughput": -1, "uploadThroughput": -1})
                            except Exception:
                                pass
                        elif kind == "error":
                            ctx, page, errors = new_ctx(base, token, vp)
                            ctx.route("**/api/v1/admin/**", lambda route_: route_.abort())
                            page.goto(base + "/admin/#" + spec["route"])
                            page.wait_for_selector(spec["main"], state="attached", timeout=15000)
                            page.wait_for_timeout(1600)
                            rec["markers_ok"] = any(m in dom_text(page) for m in spec["markers"])
                            shot_path = shots / (key + ".png")
                            reset_scroll(page)
                            page.screenshot(path=str(shot_path), full_page=True)
                            ctx.unroute("**/api/v1/admin/**")
                        elif kind == "stale":
                            ctx, page, errors = new_ctx(base, token, vp)
                            # 哈希路由保持 "#/<route>" 形态（lstrip 会得 "#obs-execlogs"
                            # → 路由表不命中，走默认 home——首轮取证两槽超时根因）
                            page.goto(base + "/admin/#" + spec["route"])
                            page.wait_for_selector(spec["main"], state="attached", timeout=15000)
                            page.wait_for_timeout(800)  # 成功载入（缓存/数据行在位）
                            ctx.route("**/api/v1/admin/**", lambda route_: route_.abort())
                            if spec.get("revisit"):
                                page.goto(base + "/admin/#" + spec["revisit"])
                                page.wait_for_timeout(400)
                                page.goto(base + "/admin/#" + spec["route"])
                            else:
                                page.click(spec["refresh"])
                            page.wait_for_selector(".stalebox", timeout=10000)
                            page.wait_for_timeout(400)
                            rec["markers_ok"] = all(m in dom_text(page) for m in spec["stale_markers"])
                            shot_path = shots / (key + ".png")
                            reset_scroll(page)
                            page.screenshot(path=str(shot_path), full_page=True)
                        elif kind == "x11":
                            ctx, page, errors = new_ctx(base, token, vp)
                            page.goto(base + "/admin/#" + spec["route"])
                            page.wait_for_selector(spec["main"], state="attached", timeout=15000)
                            page.fill("#tk-robot", ROBOT_REG)
                            page.select_option("#tk-scope", "readonly")
                            page.click("#tk-issue")
                            page.wait_for_timeout(900)
                            rec["markers_ok"] = all(m in dom_text(page) for m in spec["markers"])
                            shot_path = shots / (key + ".png")
                            reset_scroll(page)
                            page.screenshot(path=str(shot_path), full_page=True)
                        else:  # plain / empty / modal
                            ctx, page, errors = new_ctx(base, token, vp)
                            page.goto(base + "/admin/#" + spec["route"])
                            page.wait_for_selector(spec["main"], state="attached", timeout=15000)
                            # S6 可选前置交互（D2 两页需真实查询；数据步=fill/click/wait 元组）
                            for step in spec.get("interact", []):
                                if step[0] == "fill":
                                    page.fill(step[1], step[2])
                                elif step[0] == "click":
                                    page.click(step[1])
                                elif step[0] == "wait":
                                    page.wait_for_timeout(step[1])
                            rec["markers_ok"] = wait_markers(page, spec["markers"])
                            if kind == "modal":
                                page.click(spec["open"])
                                page.wait_for_selector("#modal-box", state="visible", timeout=8000)
                                page.wait_for_timeout(350)
                                rec["modal_markers_ok"] = all(
                                    m in page.locator("#modal-box").inner_text()
                                    for m in spec["modal_markers"])
                            page.wait_for_timeout(350)
                            shot_path = shots / (key + ".png")
                            reset_scroll(page)
                            page.screenshot(path=str(shot_path), full_page=True)
                        rec["dom"] = page.evaluate(DOMAUDIT_JS)
                        rec["js_errors"] = errors[:5]
                        rec["secs"] = round(time.monotonic() - t0, 1)
                        ok_png = shot_path.exists() and shot_path.stat().st_size > 0
                        rec["png_nonempty"] = bool(ok_png)
                        if not ok_png or errors:
                            failures.append(f"{key}: png_ok={ok_png} js_errors={errors[:2]}")
                        manifest["shots"][key] = rec
                        print(f"[shot] {key} markers={rec.get('markers_ok')} "
                              f"modal={rec.get('modal_markers_ok', '-')} png={rec['png_nonempty']}")
                        break  # 成功收尾（finally 关上下文后退出重试环）
                    except Exception as e:  # 取证失败即记失败项（不静默跳过）
                        err_text = str(e).replace(token, "[REDACTED]")[:400]
                        if "Timeout" in err_text and attempts < 2:
                            print(f"[shot] {key} timeout（第 {attempts} 次），同规格全新上下文重试")
                            continue  # finally 先关上下文再进下一轮
                        rec["error"] = err_text
                        rec["png_nonempty"] = (shots / (key + ".png")).exists()
                        manifest["shots"][key] = rec
                        failures.append(f"{key}: {rec['error'][:160]}")
                        print(f"[shot] {key} ERROR {rec['error'][:160]}")
                        break  # 真失败：退出重试环（已记录）
                    finally:
                        try:
                            if ctx is not None:
                                ctx.close()
                        except Exception:
                            pass
            browser.close()

        manifest["finished"] = datetime.now(timezone.utc).isoformat()
        problems = artifact_self_check()
        manifest["selfcheck_problems"] = problems
        (scratch / "manifest.json").write_text(
            json.dumps(manifest, ensure_ascii=False, indent=1), encoding="utf-8")
        if failures or problems:
            print("[selfcheck] FAIL\n  " + "\n  ".join(failures + problems))
            return 1
        print(f"[selfcheck] PASS {len(SHOTS)} shots -> {shots}")
        return 0
    finally:
        for proc in (proc_a, proc_b, proc_c, proc_x):  # 只终止自有隔离子进程
            if proc.poll() is None:
                proc.terminate()
        for proc in (proc_a, proc_b, proc_c, proc_x):
            try:
                proc.wait(timeout=15)
            except Exception:
                pass
        for log in (log_a, log_b, log_c, log_x):
            try:
                log.close()
            except Exception:
                pass


if __name__ == "__main__":
    raise SystemExit(main())

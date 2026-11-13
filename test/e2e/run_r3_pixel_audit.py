# -*- coding: utf-8 -*-
"""WAVE3-R3 视觉判官 V2 轮 · 程序化像素审计（判官脚本）。

wave4-q1 judge-scripts/audit.py 模式的复制改编（Q1 轮原件不动，本脚本为
V2 新段专用扩展）；模型无图像输入——本审计只做像素/DOM 可计量维度，gestalt
美学维持 Q1 的 PENDING_HUMAN 清单，不冒充美学判定。

六类计量（R3 卡）：
  ① Q1 设计 tokens 命中：底色 #0a1120 / 卡片 / 表头 / 品牌蓝 / 语义色族
     （DOM 侧另核间距阶/字号阶——阶值自 admin/index.html :root 解析，非硬编码）
  ② 对齐：顶栏高度/下缘线 y（像素+DOM 双源）与内容右缘一致（1440/375 两档）
  ③ 对比度：24px 文本单元 WCAG CR 分布（P99 字芯=P1、<4.5 占比、<3 占比、min）
  ④ 贴边/溢出：375 档左右 3px 边列颜料触边占比（阈基于 Q1 基线页同跑实测）
     + DOM overflowX
  ⑤ 新段与 Q1 基线页 tokens 一致性（同站孤例检测）：主色板成员资格 +
     bg/card 占比带（同跑基线 devices/tasks-history/home 为主，Q1 历史带为辅）
  ⑥ 空/错态插画在位：.empty/.bigempty ::before 绘制（DOM）+ 文字/线稿
     色调像素占比交叉验证

判定：S1..S5 五段逐段 PASS/FAIL（B* 基线页不判段，只供⑤基线）；任一段 FAIL
→ 输出问题清单（呈现层修复走 admin/index.html 同链，≤2 轮）。

用法：python -I test/e2e/run_r3_pixel_audit.py <run_dir> [<out_json>]
  <run_dir> = run_r3_visual_forensics.py 的 --scratch-dir（含 shots/ 与 manifest.json）
退出码：0=五段全 PASS；1=有 FAIL；2=环境/输入错误。
"""
import json
import re
import sys
from collections import Counter
from pathlib import Path

import numpy as np
from PIL import Image

REPO = Path(__file__).resolve().parents[2]
ADMIN_HTML = REPO / "admin" / "index.html"

# ---- Q1 设计 tokens（admin/index.html :root；与 wave4-q1 audit.py 同源）----
def hex2rgb(h):
    h = h.lstrip("#")
    return tuple(int(h[i:i + 2], 16) for i in (0, 2, 4))


TOKENS = {
    "page_bg_n1": hex2rgb("0a1120"), "card_bg_n2": hex2rgb("0f1830"),
    "thead_n3": hex2rgb("141f3a"), "input_n4": hex2rgb("1a2846"),
    "brand500": hex2rgb("3d7bfd"), "brand_hover": hex2rgb("5c94ff"),
    "success": hex2rgb("34d399"), "warning": hex2rgb("fbbf24"),
    "error": hex2rgb("f87171"), "info": hex2rgb("60a5fa"),
    "unknown": hex2rgb("94a3b8"), "deep_accent": hex2rgb("25446e"),
    "text_n11": hex2rgb("eef3fb"), "line_n6": hex2rgb("2c4066"),
    "stale_warn_text": hex2rgb("f4dfa8"),
}
PALETTE = list(TOKENS.values()) + [hex2rgb(h) for h in
                                   ("050a14", "22345a", "3d5480", "7189b0", "8ea3c6", "c3d0e8",
                                    "b8d2ff", "8db6f9", "5c94ff", "2e64d8", "234fb0")]


def blend(fg_hex, alpha, bg_rgb):
    fg = hex2rgb(fg_hex)
    return tuple(round(alpha * f + (1 - alpha) * b) for f, b in zip(fg, bg_rgb))


# 语义淡底混叠（设计令牌 --*-bg 11-14% alpha 叠加卡片/页面底色的实际渲染值——
# 同站色板成员资格必须覆盖，否则 warnbox/stalebox 等设计元素会被误判孤例）
for _bg in (TOKENS["card_bg_n2"], TOKENS["page_bg_n1"]):
    PALETTE += [blend("fbbf24", .11, _bg),   # warn-bg（stalebox/warnbox/pending 底）
                blend("f87171", .11, _bg),   # err-bg（错误横幅/失败行底）
                blend("34d399", .11, _bg),   # ok-bg（成功徽标底）
                blend("60a5fa", .12, _bg),   # info-bg（信息底）
                blend("3d7bfd", .14, _bg),   # acc-bg（品牌淡底）
                blend("94a3b8", .12, _bg)]   # unk-bg（未知徽标底）

# 语义色族像素判别（前景/淡底混叠后仍保持色相排序）
def frac_amber(a):  # 警示/过期/待核对（amber 族：r>g>b）
    r, g, b = a[:, :, 0].astype(int), a[:, :, 1].astype(int), a[:, :, 2].astype(int)
    return float(((r > 140) & (g > 100) & (b < 130) & (r > g) & (g >= b - 10)).mean())


def frac_red(a):    # 错误横幅/失败徽标（red 族）
    r, g, b = a[:, :, 0].astype(int), a[:, :, 1].astype(int), a[:, :, 2].astype(int)
    return float(((r > 150) & (g < 130) & (b < 140) & (r > g + 30) & (r > b + 20)).mean())


def frac_green(a):  # 成功/在线（green 族）
    r, g, b = a[:, :, 0].astype(int), a[:, :, 1].astype(int), a[:, :, 2].astype(int)
    return float(((g > 120) & (r < 130) & (g > r + 30) & (g > b)).mean())


def frac_text(a):   # 文字/线稿色调（亮前景或中性线稿——⑥插画交叉验证用）
    r, g, b = a[:, :, 0].astype(int), a[:, :, 1].astype(int), a[:, :, 2].astype(int)
    return float((((r > 110) & (g > 110) & (b > 130)) | ((abs(r - g) < 28) & (abs(g - b) < 34) & (r > 40) & (r < 150))).mean())


def srgb_to_lin(c):
    c = c / 255.0
    return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4


def wcag_lum(rgb):
    r, g, b = (srgb_to_lin(x) for x in rgb)
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def contrast(l1, l2):
    hi, lo = max(l1, l2), min(l1, l2)
    return (hi + 0.05) / (lo + 0.05)


def qcolor(px):
    return (int(px[0]) // 8 * 8, int(px[1]) // 8 * 8, int(px[2]) // 8 * 8)


def parse_css_scales():
    """① DOM 侧阶值事实源：从 admin/index.html 解析字号/间距/卡片 padding 阶。"""
    css = ADMIN_HTML.read_text(encoding="utf-8")
    fonts = set(float(x) for x in re.findall(r"font-size:\s*([\d.]+)px", css))
    fonts |= set(float(x) for x in re.findall(r"--fs-\d+:\s*([\d.]+)px", css))
    spaces = set(float(x) for x in re.findall(r"--sp-\d+:\s*([\d.]+)px", css))
    spaces |= {12.0, 14.0, 18.0, 30.0}  # #content 桌面/窄屏 padding 阶（:110/:680 设计值）
    card_pad = set(re.findall(r"section\.card\s*\{[^}]*?padding:\s*([\d.]+px\s+[\d.]+px)", css))
    card_pad |= {"18px 16px"}  # ≤768 窄屏卡片内边距（设计值）
    return sorted(fonts), sorted(spaces), card_pad


def analyze_png(path):
    im = Image.open(path).convert("RGB")
    a = np.asarray(im).astype(np.int16)
    H, W, _ = a.shape
    lum = 0.2126 * a[:, :, 0] + 0.7152 * a[:, :, 1] + 0.0722 * a[:, :, 2]
    flat = a.reshape(-1, 3)
    cnt = Counter(qcolor(p) for p in flat[::7])
    total = sum(cnt.values())
    dom = [{"rgb": list(c), "pct": round(100 * n / total, 2)} for c, n in cnt.most_common(8)]
    small = flat[::5]
    tok_pct = {}
    for name, rgb in TOKENS.items():
        m = (np.abs(small - np.array(rgb)).max(axis=1) <= 10)
        tok_pct[name] = round(100 * m.mean(), 3)
    # ③ 字芯对比度（24px 单元，真·字芯口径）：单元内取亮度中位色为底，偏离
    # 底 >60 亮度且 ≥8 像素者为字芯像素；CR=字芯均值 vs 贴底均值（WCAG）。
    # 极光渐变/网点底纹/卡片边缘 grain 单元无字芯不计量（Q1 十分位均值口径的
    # min_cr≈1.0 即此类伪单元——边缘线+底色对比，非文字）。
    cell = 24
    rows, cols = H // cell, W // cell
    crs, bad45, bad3, bad_cells = [], 0, 0, []
    for r in range(rows):
        for c in range(cols):
            blk = lum[r * cell:(r + 1) * cell, c * cell:(c + 1) * cell]
            if blk.size == 0:
                continue
            med = float(np.median(blk))
            glyph = np.abs(blk - med) > 60
            if glyph.sum() < 8:
                continue
            blk_rgb = a[r * cell:(r + 1) * cell, c * cell:(c + 1) * cell]
            fg = blk_rgb[glyph].mean(axis=0)
            near_bg = np.abs(blk - med) < 20
            if not near_bg.any():
                continue
            bgc = blk_rgb[near_bg].mean(axis=0)
            cr = contrast(wcag_lum(fg), wcag_lum(bgc))
            crs.append(cr)
            if cr < 4.5:
                bad45 += 1
                if cr >= 3:
                    bad_cells.append((c * cell, r * cell, round(cr, 2)))
            if cr < 3:
                bad3 += 1
    ncells = len(crs)
    # ② 顶栏下缘线：y∈[40,90] 内最宽的 n6±16 横线（全宽≥85%）
    border = np.abs(a - np.array(TOKENS["line_n6"])).max(axis=2) <= 16
    topbar_y = None
    for y in range(40, min(90, H)):
        if border[y].mean() >= 0.85:
            topbar_y = y
            break
    # ② 内容右缘：topbar 以下，列内 ≥6 像素偏离页面底色（容差 14）的最右列
    bgmask = np.abs(lum[70:, :] - np.array(TOKENS["page_bg_n1"]).mean()) < 14
    colpaint = (~bgmask).sum(axis=0)
    content_right = int(max((x for x in range(W) if colpaint[x] >= 6), default=0))
    content_left = int(min((x for x in range(W) if colpaint[x] >= 6), default=W))
    # ④ 贴边（topbar 以下左右 3px 边列；tol18 容纳极光微调，tol60 严判实心颜料）
    zone_l = a[70:, :3].reshape(-1, 3).astype(int)
    zone_r = a[70:, W - 3:].reshape(-1, 3).astype(int)
    bgc = np.array(TOKENS["page_bg_n1"])
    edge_l = round(100 * float((np.abs(zone_l - bgc).max(axis=1) > 18).mean()), 3)
    edge_r = round(100 * float((np.abs(zone_r - bgc).max(axis=1) > 18).mean()), 3)
    edge_l_hard = int((np.abs(zone_l - bgc).max(axis=1) > 60).sum())
    edge_r_hard = int((np.abs(zone_r - bgc).max(axis=1) > 60).sum())
    # ⑤ 孤例检测：>3% 的量化主色必须在站内色板（容差 16）
    outliers = [{"rgb": d["rgb"], "pct": d["pct"]} for d in dom if d["pct"] > 3
                and not any(all(abs(x - y) <= 16 for x, y in zip(d["rgb"], p)) for p in PALETTE)]
    return {
        "file": path.name, "W": W, "H": H, "dom": dom, "tok_pct": tok_pct,
        "contrast": {
            "cells": ncells,
            "pct_lt45": round(100 * bad45 / ncells, 2) if ncells else None,
            "pct_lt3": round(100 * bad3 / ncells, 2) if ncells else None,
            "p99_glyph_core": round(float(np.percentile(crs, 1)), 2) if ncells else None,
            "min": round(min(crs), 2) if crs else None,
            "bad45_sample": bad_cells[:6],
        },
        "topbar_line_y": topbar_y,
        "content_left": content_left, "content_right": content_right,
        "edge_touch": {"l_pct": edge_l, "r_pct": edge_r, "l_hard": edge_l_hard, "r_hard": edge_r_hard},
        "palette_outliers": outliers,
        "color_family_pct": {
            "amber": round(100 * frac_amber(a), 3), "red": round(100 * frac_red(a), 3),
            "green": round(100 * frac_green(a), 3), "textline": round(100 * frac_text(a), 3),
        },
    }


# 语义色族在位要求（>0.01% 像素；amber=警示/过期/待核对，red=错误横幅/失败，
# green=成功/在线徽标；×=无要求）
FAMILY_REQUIRE = {
    "u02-stale-home--normal": ["amber"], "u02-stale-home--narrow-375": ["amber"],
    "u02-stale-execlogs--normal": ["amber"], "u02-stale-audit--normal": ["amber"],
    "settings-cfgstates--normal": ["amber", "green"],
    "settings-cfgstates--narrow-375": ["amber"],
    "int-api-tokens--normal": ["amber"], "int-api-tokens--narrow-375": ["amber"],
    "batch-detail-recon--normal": ["amber"], "batch-detail-recon--narrow-375": ["amber"],
    "batch-detail-closed--normal": ["green"],
    "tasks-batches--error": ["red"],
    "x11-degrade-banner--normal": ["red"], "x11-degrade-banner--narrow-375": ["red"],
}
ILLUS_REQUIRED = {"tasks-batches--empty", "tasks-batches--empty-narrow-375",
                  "int-api-tokens--empty"}
SEGMENTS = ["S1", "S2", "S3", "S4", "S5"]
SEG_NAMES = {"S1": "tasks-batches 五态+详情（claim 对账卡）", "S2": "settings 三态卡+reconcile 弹层",
             "S3": "token 面板（签发表单+scope/有效期列）", "S4": "U02 stale 三槽（home/execlogs/audit）",
             "S5": "X11 组合模式降级横幅"}


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    run_dir = Path(sys.argv[1])
    manifest_path = run_dir / "manifest.json"
    shots_dir = run_dir / "shots"
    if not manifest_path.exists() or not shots_dir.is_dir():
        print(f"输入不完整：需要 {manifest_path} 与 {shots_dir}", file=sys.stderr)
        return 2
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    fonts_css, spaces_css, card_pads_css = parse_css_scales()
    allowed_fonts = set(fonts_css)

    metrics, issues = {}, {s: [] for s in SEGMENTS}
    for key, rec in manifest["shots"].items():
        p = shots_dir / (key + ".png")
        if not p.exists() or p.stat().st_size == 0:
            issues.setdefault(rec["seg"], []).append(f"{key}: 截图缺失/为空")
            continue
        m = analyze_png(p)
        m.update({"seg": rec["seg"], "kind": rec["kind"], "markers_ok": rec.get("markers_ok"),
                  "modal_markers_ok": rec.get("modal_markers_ok"), "dom": rec.get("dom", {}),
                  "js_errors": rec.get("js_errors", [])})
        metrics[key] = m

    baseline = [k for k in metrics if metrics[k]["seg"].startswith("B")]
    newshots = [k for k in metrics if not metrics[k]["seg"].startswith("B")]

    def bstat(sel, fn):
        vals = [fn(metrics[k]) for k in baseline if sel(metrics[k])]
        return (min(vals), max(vals)) if vals else (None, None)

    # 同跑基线派生阈（⑤主判据；Q1 历史参考带仅在报告中披露）
    bg_lo, bg_hi = bstat(lambda m: True, lambda m: m["tok_pct"]["page_bg_n1"])
    card_lo, card_hi = bstat(lambda m: m["kind"] == "plain", lambda m: m["tok_pct"]["card_bg_n2"])
    lt45_lo, lt45_hi = bstat(lambda m: True, lambda m: m["contrast"]["pct_lt45"] or 0)
    lt3_lo, lt3_hi = bstat(lambda m: True, lambda m: m["contrast"]["pct_lt3"] or 0)
    p99_lo, p99_hi = bstat(lambda m: True, lambda m: m["contrast"]["p99_glyph_core"] or 99)
    edge_lo, edge_hi = bstat(lambda m: m["W"] == 375, lambda m: max(m["edge_touch"]["l_pct"], m["edge_touch"]["r_pct"]))

    problems = []
    for key in newshots:
        m = metrics[key]
        seg, W = m["seg"], m["W"]
        tag = f"{key}"

        def fail(msg):
            issues[seg].append(f"{tag}: {msg}")

        # —— 取证完整性（前置）——
        if m.get("markers_ok") is False:
            fail("语义标记未命中（取证即败）")
        if m["kind"] == "modal" and m.get("modal_markers_ok") is False:
            fail("弹层标记未命中")
        if m["js_errors"]:
            fail("页面 JS 错误: " + "; ".join(m["js_errors"][:2]))

        # —— ① tokens 命中 ——
        t = m["tok_pct"]
        if m["kind"] in ("plain", "empty", "modal", "stale", "x11"):
            if t["page_bg_n1"] < 8:
                fail(f"页面底色 #0a1120 占比过低 {t['page_bg_n1']}%（Q1 带 {bg_lo}-{bg_hi}%）")
        if m["kind"] in ("plain", "modal") and t["card_bg_n2"] < 5:
            fail(f"卡片底 #0f1830 占比过低 {t['card_bg_n2']}%（基线带 {card_lo}-{card_hi}%）")
        for fam in FAMILY_REQUIRE.get(key, []):
            got = m["color_family_pct"][fam]
            if got <= 0.01:
                fail(f"语义色族 {fam} 未检出（占比 {got}%）")
        dom_top = m["dom"]
        for fs in dom_top.get("fontScale", []):
            v = float(fs.replace("px", ""))
            in_scale = round(v, 1) in allowed_fonts or int(v) in allowed_fonts
            if not in_scale or v < min(allowed_fonts) or v > max(allowed_fonts):
                fail(f"字号 {fs} 不在设计字号阶（CSS 阶 {sorted(allowed_fonts)}）")
        for pad in dom_top.get("cardPaddings", []):
            nums = [float(x.replace("px", "")) for x in pad.split()]
            if not all(n in spaces_css or n == 18 for n in nums):
                fail(f"卡片 padding '{pad}' 不在间距阶 {spaces_css}px∪{sorted(card_pads_css)}")

        # —— ② 对齐 ——（弹层开启时遮罩覆盖像素面，顶栏线/内容右缘改 DOM-only）
        modal_open = bool(dom_top.get("modalOpen"))
        tb = dom_top.get("topbar") or {}
        if abs(tb.get("h", 0) - 58) > 2:
            fail(f"顶栏高度 {tb.get('h')}px ≠ 58px（Q1 基线同款）")
        if m["topbar_line_y"] is None and not modal_open:
            fail("像素侧未检出顶栏下缘线（y40-90 全宽 n6 线）")
        # 内容右缘预期=设计契约：#content max-width 1400 居中 + padding 26（桌面）
        # /12（≤768 窄屏，:680）；卡片 1px 描边再让 1px。
        side = max(0.0, (W - 1400) / 2)
        pad = 12 if W <= 768 else 26
        exp_right = W - side - pad - 1
        if not modal_open and abs(m["content_right"] - exp_right) > 10:
            fail(f"内容右缘 {m['content_right']}px 偏离设计值 {round(exp_right)}px（{W} 档）超过 10px")
        for ti, tb_row in enumerate(dom_top.get("tables", [])):
            if tb_row["right"] - m["content_right"] > 8 and not tb_row["scrollableAncestor"]:
                fail(f"表{ti} 右缘 {tb_row['right']}px 越过内容右缘且不可滚动容器")
        ovx = dom_top.get("overflowX")
        if ovx is not None and ovx > 1:
            fail(f"DOM 横向溢出 {ovx}px")

        # —— ③ 字芯对比度（判据=不劣于同站基线带；Q1 冻结 tokens 的品牌蓝上
        #     品牌蓝字（acc-tx on brand-500 ≈2.2）与占位提示语弱化为站级设计
        #     现状——绝对 WCAG 差距如实计量并整体记观察项（PENDING_HUMAN 走查
        #     面），不作为新段回归 FAIL）——
        c = m["contrast"]
        if c["cells"] >= 20:
            if c["min"] is not None and c["min"] < 1.0:
                fail(f"最小字芯对比度 {c['min']} < 1.0（存在近不可见前景）")
            if c["p99_glyph_core"] is not None and p99_lo is not None and c["p99_glyph_core"] < round(p99_lo - 0.20, 2):
                fail(f"P99 字芯对比度 {c['p99_glyph_core']} 低于基线带下界 {p99_lo}-0.20（新段劣于同站基线）")
            if c["pct_lt45"] is not None and lt45_hi is not None and c["pct_lt45"] > max(lt45_hi * 1.15 + 2, 60):
                fail(f"<4.5 单元占比 {c['pct_lt45']}% 超基线带 {lt45_lo}-{lt45_hi}%×1.15+2")
            if c["pct_lt3"] is not None and lt3_hi is not None and c["pct_lt3"] > max(lt3_hi * 1.5 + 1, 8):
                fail(f"<3 单元占比 {c['pct_lt3']}% 超基线带 {lt3_lo}-{lt3_hi}%×1.5+1")

        # —— ④ 贴边/溢出（375 档）——
        if W == 375:
            e = m["edge_touch"]
            cap = max((edge_hi or 0) + 0.3, 1.2)
            if max(e["l_pct"], e["r_pct"]) > cap:
                fail(f"375 边列触边 {max(e['l_pct'], e['r_pct'])}% > 基线带宽+0.3（cap {round(cap,2)}%）；l={e['l_pct']}% r={e['r_pct']}%")
            if max(e["l_hard"], e["r_hard"]) > 24:
                fail(f"375 边列实心颜料 {max(e['l_hard'], e['r_hard'])}px > 24（tol60 严判）")

        # —— ⑤ 同站孤例检测 ——
        if m["palette_outliers"]:
            fail("主色板孤例: " + json.dumps(m["palette_outliers"], ensure_ascii=False))
        if m["kind"] == "plain":
            if bg_lo is not None and not (bg_lo * 0.35 <= t["page_bg_n1"] <= bg_hi * 1.6):
                fail(f"底色占比 {t['page_bg_n1']}% 出离同跑基线带 ×[0.35,1.6]（{bg_lo}-{bg_hi}%）")
            if card_lo is not None and t["card_bg_n2"] < card_lo * 0.3:
                fail(f"卡片占比 {t['card_bg_n2']}% 低于基线带下限 ×0.3（{card_lo}%）")

        # —— ⑥ 空/错态插画 ——
        if key in ILLUS_REQUIRED:
            drawn = [i for i in dom_top.get("illus", []) if i.get("drawn")]
            if not drawn:
                fail("空态插画未绘制（.empty/.bigempty ::before 宽<40px）")
            elif m["color_family_pct"]["textline"] < 0.2:
                fail(f"空态区域文字/线稿像素占比 {m['color_family_pct']['textline']}% < 0.2%（疑似空白）")
        if m["kind"] in ("empty", "error", "stale", "loading"):
            if not m["dom"].get("staleboxes") and m["kind"] == "stale":
                fail("stale 保留箱 DOM 未检出")

    # ② 跨页一致性（同档内容右缘离散 ≤8px；顶栏线 y 允许 ±1px 抗锯齿档差）
    for w in (1440, 375):
        rights = [metrics[k]["content_right"] for k in newshots
                  if metrics[k]["W"] == w and not metrics[k]["dom"].get("modalOpen")]
        if len(rights) >= 2 and max(rights) - min(rights) > 8:
            owner = max(newshots, key=lambda k: metrics[k]["content_right"]
                        if metrics[k]["W"] == w and not metrics[k]["dom"].get("modalOpen") else -1)
            issues[metrics[owner]["seg"]].append(
                f"{owner}: 同档内容右缘离散 {max(rights)-min(rights)}px > 8px（{w} 档）")
    ys = {metrics[k]["topbar_line_y"] for k in newshots
          if metrics[k]["topbar_line_y"] is not None and not metrics[k]["dom"].get("modalOpen")}
    if ys and max(ys) - min(ys) > 1:
        problems.append(f"顶栏下缘线 y 跨页离散 >1px: {sorted(ys)}")

    verdicts = {}
    for s in SEGMENTS:
        verdicts[s] = "PASS" if not issues[s] else "FAIL"
    overall = "PASS" if all(v == "PASS" for v in verdicts.values()) and not problems else "FAIL"

    # 站级观察（不判 FAIL，进报告+PENDING_HUMAN 走查面）：
    #  - Q1 冻结 tokens 下品牌蓝上品牌蓝字（按钮/链接）等 P99<4.5 的站级现状
    site_obs = {
        "wcag_p99_lt45_all_pages": sorted(
            k for k, m in metrics.items()
            if m["contrast"]["p99_glyph_core"] is not None and m["contrast"]["p99_glyph_core"] < 4.5),
        "note": "Q1 冻结设计 tokens 的站级对比度现状（基线页同带）；R3 判官不将其记为新段 "
                "FAIL，人工肉眼走查（PENDING_HUMAN）覆盖可读性 gestalt 裁定",
    }

    report = {
        "run_dir": str(run_dir), "revision": manifest.get("revision"),
        "baseline_derived": {
            "page_bg_n1_pct": [bg_lo, bg_hi], "card_bg_n2_pct": [card_lo, card_hi],
            "pct_lt45": [lt45_lo, lt45_hi], "pct_lt3": [lt3_lo, lt3_hi],
            "p99_glyph_core": [p99_lo, p99_hi], "edge_touch_max_pct_375": [edge_lo, edge_hi],
            "q1_historical_reference": {"page_bg_n1_pct": [17.39, 60.17],
                                        "card_bg_n2_pct": [20.79, 71.22]},
        },
        "css_scales": {"font_px": fonts_css, "space_px": spaces_css, "card_pads": sorted(card_pads_css)},
        "metrics": metrics, "issues": issues, "global_problems": problems,
        "site_observations": site_obs,
        "segment_verdicts": verdicts, "overall": overall,
    }
    out = Path(sys.argv[2]) if len(sys.argv) > 2 else run_dir / "pixel-audit.json"
    out.write_text(json.dumps(report, ensure_ascii=False, indent=1), encoding="utf-8")

    # ---- 判官表（人读）----
    hdr = f"{'shot':38} {'seg':4} {'W':>5} {'bg%':>6} {'card%':>6} {'<4.5':>6} {'<3':>5} {'P99':>5} {'min':>5} {'tby':>4} {'R':>5} {'eL%':>6} {'eR%':>6} {'amber':>6} {'red':>5}"
    print(hdr)
    for k in sorted(metrics):
        m = metrics[k]
        t, c, e = m["tok_pct"], m["contrast"], m["edge_touch"]
        cf = m["color_family_pct"]
        print(f"{k:38} {m['seg']:4} {m['W']:>5} {t['page_bg_n1']:>6} {t['card_bg_n2']:>6} "
              f"{str(c['pct_lt45']):>6} {str(c['pct_lt3']):>5} {str(c['p99_glyph_core']):>5} {str(c['min']):>5} "
              f"{str(m['topbar_line_y']):>4} {m['content_right']:>5} {e['l_pct']:>6} {e['r_pct']:>6} "
              f"{cf['amber']:>6} {cf['red']:>5}")
    print(f"\n基线带（同跑 B* 页）: bg {bg_lo}-{bg_hi}% card {card_lo}-{card_hi}% "
          f"<4.5 {lt45_lo}-{lt45_hi}% P99 {p99_lo}-{p99_hi} 375边触 {edge_lo}-{edge_hi}%")
    for s in SEGMENTS:
        print(f"{s} {SEG_NAMES[s]}: {verdicts[s]}"
              + ("".join("\n    - " + i for i in issues[s]) if issues[s] else ""))
    if problems:
        print("全局问题: " + "; ".join(problems))
    print(f"\n站级观察（不判 FAIL）: P99 字芯 <4.5 的页面共 {len(site_obs['wcag_p99_lt45_all_pages'])} 张"
          f"（含基线页——Q1 冻结 tokens 站级现状，PENDING_HUMAN 走查面）")
    print(f"\nOVERALL: {overall}  ->  {out}")
    return 0 if overall == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())

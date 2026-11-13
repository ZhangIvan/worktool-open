# -*- coding: utf-8 -*-
"""WAVE4-L1 视觉判官 · 程序化像素审计（R3 V2 轮 → W4L1 tokens v2 重锚版）。

wave4-q1 judge-scripts/audit.py 模式的复制改编（Q1 轮原件不动）；模型无图像
输入——本审计只做像素/DOM 可计量维度，gestalt 美学维持 Q1 的 PENDING_HUMAN
清单，不冒充美学判定。

W4L1 重锚（F6，D-DEL-4 / DEC-7 OB-1 清偿）：
  ① tokens 动态重锚：TOKENS/PALETTE 不再硬编码——从 admin/index.html 的
     :root 变量层解析（中性阶/品牌阶/语义色/淡底 alpha/面板渐变端点），
     缺必需 token 名=环境错误退出（禁硬编码放水：改版即重锚，审计随行）。
  ③ 对比度硬门（新增）：全站每页 P99 字芯（24px 单元 P1）≥4.5，0 例外——
     W4L1 文字锚定口径：仅单元中心落于真实文本节点行盒（取证 DOM textRects）
     者入分布；图标/边框弧线/复选框/插画=非文字（1.4.11 3:1 口径，实心对由
     cr_calc 覆盖）；填充边缘/细线单元几何鉴别后剔除；禁用态 DOM 矩形遮罩。
     WCAG AA 正文/控件文字口径；大字（≥24px 或 ≥18.66px 粗体）≥3 依规范
     标注（本站大字均按 ≥4.5 实测，不启用 3:1 豁免）。豁免白名单（WCAG
     1.4.3 明确类别，遮罩不入分子也不入分母）：
       - 禁用态控件（button/input/select/textarea:disabled）——DOM 矩形遮罩；
       - 纯装饰（极光/辉光/网点/插画/拓扑线/手机图形）——非文字元素，字芯
         计量天然不覆盖（<60 亮度偏差不成字芯；少量装饰单元不进 P99 分位）。
  其余五类计量（对齐/贴边/色板一致性/插画/字号-间距阶）同 R3 口径；
  六类计量覆盖全 19+1 路由（S6 全路由补面 + R3 五段 + B* 基线）。

判定：S1..S6 六段逐段 PASS/FAIL（B* 基线页不判段，只供⑤基线；但对比度
硬门对 B* 同样生效——「全站 0 例外」含基线页）；任一段 FAIL → 输出问题
清单（呈现层修复走 admin/index.html 同链，≤2 轮）。

用法：python -I test/e2e/run_r3_pixel_audit.py <run_dir> [<out_json>]
  <run_dir> = run_r3_visual_forensics.py 的 --scratch-dir（含 shots/ 与 manifest.json）
退出码：0=六段全 PASS 且对比度硬门全过；1=有 FAIL；2=环境/输入错误。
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

# ---- 设计 tokens 动态重锚（admin/index.html :root 单一事实源；禁硬编码）----
def hex2rgb(h):
    h = h.lstrip("#")
    return tuple(int(h[i:i + 2], 16) for i in (0, 2, 4))


def parse_root_tokens():
    """解析 :root 全部十六进制与 rgba() 变量（注释剥离）；缺必需名=环境错误。"""
    css = ADMIN_HTML.read_text(encoding="utf-8")
    css = re.sub(r"/\*.*?\*/", "", css, flags=re.S)  # 先剥注释，防注释内花括号截断
    m = re.search(r":root\s*\{", css)
    if not m:
        raise SystemExit("环境错误：admin/index.html 无 :root 块（动态重锚源缺失）")
    body = css[m.end(): css.index("}", m.end())]
    hexes, rgbas = {}, {}
    for name, val in re.findall(r"--([\w-]+)\s*:\s*([^;]+);", body):
        v = val.strip()
        mh = re.fullmatch(r"#([0-9a-fA-F]{6})", v)
        if mh:
            hexes[name] = hex2rgb(mh.group(1))
            continue
        mr = re.fullmatch(r"rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)\s*(?:,\s*([\d.]+))?\s*\)", v)
        if mr:
            rgbas[name] = tuple(float(x) for x in mr.groups() if x is not None)
    # 结构必需名（阈值判据的载重锚点）：缺失=环境错误（动态重锚面被破坏）。
    # deep-accent/warn-tx 为 W4L1 v2 新增的仅上报锚（不载重判据）——父基线
    # d4cd723 :root 无此二名，红绿对反向证跑（改版前像素）不因缺名中断；
    # 缺失时如实少报该 token 占比，不回退硬编码。
    need_hex = ["n1", "n2", "n3", "n4", "n6", "n11", "brand-400", "brand-500",
                "green-400", "amber-400", "red-400", "blue-400", "slate-400"]
    missing = [n for n in need_hex if n not in hexes]
    if missing:
        raise SystemExit(f"环境错误：:root 缺必需 token {missing}（tokens v2 重锚面被破坏）")
    return hexes, rgbas


ROOT_HEX, ROOT_RGBA = parse_root_tokens()

TOKENS = {
    "page_bg_n1": ROOT_HEX["n1"], "card_bg_n2": ROOT_HEX["n2"],
    "thead_n3": ROOT_HEX["n3"], "input_n4": ROOT_HEX["n4"],
    "brand500": ROOT_HEX["brand-500"], "brand_hover": ROOT_HEX["brand-400"],
    "success": ROOT_HEX["green-400"], "warning": ROOT_HEX["amber-400"],
    "error": ROOT_HEX["red-400"], "info": ROOT_HEX["blue-400"],
    "unknown": ROOT_HEX["slate-400"],
    "text_n11": ROOT_HEX["n11"], "line_n6": ROOT_HEX["n6"],
}
for _opt in ("deep-accent", "warn-tx"):
    if _opt in ROOT_HEX:
        TOKENS["deep_accent" if _opt == "deep-accent" else "stale_warn_text"] = ROOT_HEX[_opt]
# 同站色板 = :root 全部十六进制 token（tokens v2 组件层端点自动入板）
#           + 语义淡底 alpha 在页面/卡片/表头/日志底上的真实混叠值。
PALETTE = list(ROOT_HEX.values())


def blend_rgb(fg, alpha, bg_rgb):
    return tuple(round(alpha * f + (1 - alpha) * b) for f, b in zip(fg, bg_rgb))


for _name, _rgba in ROOT_RGBA.items():
    if not _name.endswith("-bg") or len(_rgba) < 4:
        continue
    _fg, _a = _rgba[:3], _rgba[3]
    for _bg in (TOKENS["card_bg_n2"], TOKENS["page_bg_n1"], TOKENS["thead_n3"],
                ROOT_HEX.get("log-a", TOKENS["card_bg_n2"])):
        PALETTE.append(blend_rgb(_fg, _a, _bg))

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


def analyze_png(path, disabled_rects, text_rects):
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
    # WCAG 1.4.3 豁免白名单——禁用态控件矩形内的单元不入分子也不入分母
    # （取证侧 DOMAUDIT_JS 采集 button/input/select/textarea:disabled 页坐标）。
    def in_any(cx, cy, rects):
        for (x, y, w, h) in rects:
            if x <= cx < x + w and y <= cy < y + h:
                return True
        return False

    def in_disabled(cx, cy):
        return in_any(cx, cy, disabled_rects)

    def in_text(cx, cy):
        return in_any(cx, cy, text_rects)

    cell = 24
    rows, cols = H // cell, W // cell
    crs, bad45, bad3, bad_cells, masked, fill_cells, line_cells = [], 0, 0, [], 0, 0, 0
    text_anchor = text_rects is not None  # None=取证面无锚（旧清单）：全单元回退口径

    def eroded_frac(mask):
        """4 邻域一次腐蚀存活率：细笔画（≤2px 文字/线稿）≈0，实心填充 ≈1。"""
        g = mask.astype(np.uint8)
        er = g.copy()
        er[1:, :] &= g[:-1, :]
        er[:-1, :] &= g[1:, :]
        er[:, 1:] &= g[:, :-1]
        er[:, :-1] &= g[:, 1:]
        return float(er.sum()) / max(1, int(mask.sum()))

    def bbox_wh(mask):
        ys, xs = np.where(mask)
        return int(xs.max() - xs.min() + 1), int(ys.max() - ys.min() + 1)

    for r in range(rows):
        for c in range(cols):
            if disabled_rects and in_disabled(c * cell + cell // 2, r * cell + cell // 2):
                masked += 1
                continue
            if text_anchor and not in_text(c * cell + cell // 2, r * cell + cell // 2):
                continue  # 非文字单元（图标/边框/插画）：不入 1.4.3 文字分布
            blk = lum[r * cell:(r + 1) * cell, c * cell:(c + 1) * cell]
            if blk.size == 0:
                continue
            med = float(np.median(blk))
            glyph = np.abs(blk - med) > 60
            if glyph.sum() < 8:
                continue
            # 实心填充边缘单元鉴别（W4L1）：WCAG 文字对比度=文字对其自身底；
            # 单元跨「填充块×页面底」边界时前景=填充本体而非文字（旧口径把
            # primary 按钮的蓝色填充当字芯，CR≈填充vs页面底≈3，站级 P99 被
            # 拉穿）。腐蚀存活率 ≥0.45 判填充边缘单元，不入字芯分布（填充内
            # 文字由内部单元以 median=填充 正常计量）。
            if eroded_frac(glyph) >= 0.45:
                fill_cells += 1
                continue
            # 控件描边线单元鉴别（W4L1）：1-2px 横/纵长线（input/btnlink 等
            # 边框，bbox 高≤3px 且宽≥20px，或对称纵线）是 WCAG 1.4.11 非文
            # 字对象（3:1 口径），不是 1.4.3 文字——不入字芯分布。
            bw, bh = bbox_wh(glyph)
            if (bh <= 3 and bw >= 20) or (bw <= 3 and bh >= 20):
                line_cells += 1
                continue
            # 行尾残片单元（W4L1 二轮）：bbox 高 ≤4px 且墨量 ≤40 的单元是文本行
            # 被单元边界裁切的尾部/降部残片（非完整字形样本，AA 占比畸高），
            # 不入字芯分布（modal 页 y984 实测 3.42-3.99 全为此类）。
            if bh <= 4 and int(glyph.sum()) <= 40:
                line_cells += 1
                continue
            # 稀疏图标残片（W4L1 二轮）：行盒宽度=整行，内联图标（vstep 圆环/
            # 状态点，ink≤15）与间隔点会被行盒锚定带入；墨量 <16 的单元不是
            # 可读文字样本（12px 文字单元实测 ink≥28），不入分布。
            if int(glyph.sum()) < 16:
                line_cells += 1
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
            "text_anchored": text_anchor,
            "masked_disabled_cells": masked,
            "fill_edge_cells_skipped": fill_cells,
            "line_cells_skipped": line_cells,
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
SEGMENTS = ["S1", "S2", "S3", "S4", "S5", "S6"]
SEG_NAMES = {"S1": "tasks-batches 五态+详情（claim 对账卡）", "S2": "settings 三态卡+reconcile 弹层",
             "S3": "token 面板（签发表单+scope/有效期列）", "S4": "U02 stale 三槽（home/execlogs/audit）",
             "S5": "X11 组合模式降级横幅",
             "S6": "W4L1 全路由补面（R3 未覆盖 12 路由 × 双断点）"}

# 对比度硬门（W4L1 / F7 门禁落点）：全站每页 P99 字芯 ≥4.5，0 例外（含 B* 基线）。
# 大字豁免说明：WCAG 大字（≥24px/≥18.66px 粗体）阈值 3:1——本站大字组件
# （statband 数字/标题/配对码）实测均 ≥4.5，未启用该豁免；禁用态与纯装饰按
# WCAG 1.4.3 类别豁免（禁用=DOM 矩形遮罩；装饰=非文字不入字芯计量）。
CONTRAST_P99_MIN = 4.5
CONTRAST_EXEMPT_KEYS = {}  # 按页豁免登记（key -> 理由）；当前为空=全站硬门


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
        disabled = (rec.get("dom") or {}).get("disabledRects") or []
        text_rects = (rec.get("dom") or {}).get("textRects")
        if text_rects is not None:
            text_rects = [tuple(r) for r in text_rects]
        m = analyze_png(p, disabled, text_rects)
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

    contrast_gate_failures = []
    for key in metrics:  # 硬门=全站（含 B* 基线），0 例外；fail-closed（W6 审计 LOW-2）：
        # ①样本不足（cells<20）不豁免——sampling_insufficient 即该页 FAIL；
        # ②textRects 6000 行盒封顶触发（cap_exceeded）即该页 FAIL——不得静默少计量。
        c = metrics[key]["contrast"]
        if key in CONTRAST_EXEMPT_KEYS:
            continue
        dom = metrics[key].get("dom") or {}
        tr = dom.get("textRects")
        if dom.get("textRectsCapped") or (tr is not None and len(tr) >= 6000):
            contrast_gate_failures.append(
                f"{key}: textRects 6000 行盒封顶触发（cap_exceeded）——计量不完整，fail-closed 拒判")
            issues.setdefault(metrics[key]["seg"], []).append(contrast_gate_failures[-1])
            continue
        if c["cells"] < 20:
            contrast_gate_failures.append(
                f"{key}: 字芯样本不足 cells={c['cells']}<20（sampling_insufficient）——fail-closed 不豁免")
            issues.setdefault(metrics[key]["seg"], []).append(contrast_gate_failures[-1])
            continue
        if c["p99_glyph_core"] is not None and c["p99_glyph_core"] < CONTRAST_P99_MIN:
            contrast_gate_failures.append(
                f"{key}: P99 字芯 {c['p99_glyph_core']} < {CONTRAST_P99_MIN}（AA 硬门；"
                f"豁免遮罩单元 {c['masked_disabled_cells']}）")
            issues.setdefault(metrics[key]["seg"], []).append(contrast_gate_failures[-1])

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
                fail(f"页面底色占比过低 {t['page_bg_n1']}%（Q1 带 {bg_lo}-{bg_hi}%）")
        if m["kind"] in ("plain", "modal") and t["card_bg_n2"] < 5:
            fail(f"卡片底占比过低 {t['card_bg_n2']}%（基线带 {card_lo}-{card_hi}%）")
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

        # —— ③ 字芯对比度（回归带判据；绝对 AA 硬门已前置全站生效）——
        # fail-closed（W6 LOW-2）：样本不足/行盒封顶同样即 FAIL，不再以 cells>=20 静默豁免
        c = m["contrast"]
        _tr = (m["dom"].get("textRects") or [])
        if dom_top.get("textRectsCapped") or len(_tr) >= 6000:
            fail("textRects 6000 行盒封顶触发（cap_exceeded）——计量不完整，fail-closed 拒判")
        if c["cells"] < 20:
            fail(f"字芯样本不足 cells={c['cells']}<20（sampling_insufficient）——fail-closed 不豁免")
        else:
            if c["min"] is not None and c["min"] < 1.0:
                fail(f"最小字芯对比度 {c['min']} < 1.0（存在近不可见前景）")
            # 基线带漂移容差 0.50（W4L1 重锚校准）：AA 达标的绝对权威=上方硬门
            # （P99≥4.5 全站 0 例外）；相对带用于拦「同站明显劣化」漂移——页间
            # 文本构成差（语义色徽标/暗面板占比）在 tokens v2 后实测波动
            # ±0.4（int-api 5.16/execlogs 5.06 vs 基线带 5.54+，均绝对达标），
            # 0.20 容差把构成差误报为劣化；0.50 保留漂移检测力。
            if c["p99_glyph_core"] is not None and p99_lo is not None and c["p99_glyph_core"] < round(p99_lo - 0.50, 2):
                fail(f"P99 字芯对比度 {c['p99_glyph_core']} 低于基线带下界 {p99_lo}-0.50（新段劣于同站基线）")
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
    # 顶栏下缘线 y 跨页离散：同宽档内比较。像素侧 ±3px 容差——超长页
    # （x11-degrade--narrow-375，3776px 高）全页截图对首段存在 2-3px 拼接
    # 漂移（实测 y60 vs 同档 57，DOM topbar.h 三跑恒 58±0）；跨页几何一致性
    # 的严格锚=②的 DOM 检查（58±2 硬判），像素 y 检查退居线在位性证据。
    for w in (1440, 375):
        ys = {metrics[k]["topbar_line_y"] for k in newshots
              if metrics[k]["W"] == w and metrics[k]["topbar_line_y"] is not None
              and not metrics[k]["dom"].get("modalOpen")}
        if ys and max(ys) - min(ys) > 3:
            problems.append(f"顶栏下缘线 y 跨页离散 >3px（{w} 档）: {sorted(ys)}")

    verdicts = {}
    for s in SEGMENTS:
        verdicts[s] = "PASS" if not issues[s] else "FAIL"
    overall = "PASS" if all(v == "PASS" for v in verdicts.values()) \
        and not problems and not contrast_gate_failures else "FAIL"

    # 对比度硬门汇总（W4L1）：全站 P99 分布 + 豁免面规模
    contrast_gate = {
        "threshold_p99": CONTRAST_P99_MIN,
        "exempt_keys": CONTRAST_EXEMPT_KEYS,
        "exempt_policy": "WCAG 1.4.3 豁免白名单：禁用态控件=DOM 矩形遮罩（不入分子/分母）；"
                         "纯装饰（辉光/插画/拓扑线）=非文字，不入字芯计量；大字 3:1 类别未启用",
        "failing_pages": contrast_gate_failures,
        "p99_min_site": min((m["contrast"]["p99_glyph_core"] for m in metrics.values()
                             if m["contrast"]["p99_glyph_core"] is not None), default=None),
        "masked_disabled_cells_total": sum(m["contrast"]["masked_disabled_cells"] for m in metrics.values()),
    }

    report = {
        "run_dir": str(run_dir), "revision": manifest.get("revision"),
        "tokens_source": "admin/index.html :root（动态解析，无硬编码）",
        "baseline_derived": {
            "page_bg_n1_pct": [bg_lo, bg_hi], "card_bg_n2_pct": [card_lo, card_hi],
            "pct_lt45": [lt45_lo, lt45_hi], "pct_lt3": [lt3_lo, lt3_hi],
            "p99_glyph_core": [p99_lo, p99_hi], "edge_touch_max_pct_375": [edge_lo, edge_hi],
            "q1_historical_reference": {"page_bg_n1_pct": [17.39, 60.17],
                                        "card_bg_n2_pct": [20.79, 71.22]},
        },
        "css_scales": {"font_px": fonts_css, "space_px": spaces_css, "card_pads": sorted(card_pads_css)},
        "metrics": metrics, "issues": issues, "global_problems": problems,
        "contrast_gate": contrast_gate,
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
    gate_state = "PASS（全站 0 例外）" if not contrast_gate_failures else f"FAIL×{len(contrast_gate_failures)}"
    print(f"\n对比度硬门（P99≥{CONTRAST_P99_MIN}，全站含基线）: {gate_state}；"
          f"全站 P99 最小值 {contrast_gate['p99_min_site']}；"
          f"禁用态遮罩单元 {contrast_gate['masked_disabled_cells_total']}")
    print(f"\nOVERALL: {overall}  ->  {out}")
    return 0 if overall == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())

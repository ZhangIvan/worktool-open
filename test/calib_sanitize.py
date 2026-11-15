#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""uiautomator 实机 XML dump → 净化合成夹具（CALIB provenance 收编，Wave7 L2 离线面）。

来源：Wave6 C2 实战脚本（2026-11-13 scratch `w6c2-sanitize-runner.txt`）参数化提炼，
不内置任何绝对路径 / 真实姓名 / 设备 IP——页面标记、白名单、值 rid 全部经参数传入。

流程（与 Wave6 C2 实战口径一致）：
  1. 多窗口根选择：在 dump 顶层 node 中取 package=目标包 的候选根，命中
     「页面标记 rid」（resource-id 后缀匹配）的必须恰好 1 个——选它作为活动窗口根；
  2. 净化：值族 rid（如 cxt）非空 text → "Synthetic value"；其余非白名单非空
     text → "Synthetic text"；content-desc 一律清空；
  3. 写出：`<?xml version='1.0' encoding='utf-8'?>` + `<hierarchy rotation="0">`
     包裹的单行 node 树（与 android/feature/executor/src/test/resources/profile503/
     既有合成夹具同格式）。

写前自检（write 模式内建）：净化后子树内不得残留白名单外 text / 非空 content-desc，
残留即判工具缺陷，退出码 2，不落盘。

--check-pii 模式（只读门禁，不写文件）：对「净化后的树」做关键词扫描——
  - 残留检查：净化后仍存在白名单外非空 text 或非空 content-desc → 命中；
  - 关键词检查：--keyword（可重复，不区分大小写子串）命中净化后 text/content-desc → 命中。
  白名单标签命中关键词同样计命中（配置冲突需人工裁决）。命中退出码 1。

退出码：0 = 全部成功/扫描干净；1 = --check-pii 发现命中；2 = 用法/环境/文件错误。

用法示例（cwd 任意，路径全部显式传入）：
  python -I test/calib_sanitize.py \\
      --whitelist-file wl.txt --allow 消息 --allow 通讯录 \\
      --output-dir build/fixtures \\
      "dumps/raw-01-message.xml=ibi" "dumps/raw-02-drawer.xml=mfv"
  （输入项为 `路径` 或 `路径=页面标记rid`；裸路径统一用 --marker-rid）
  python -I test/calib_sanitize.py --check-pii --keyword 某关键词 \\
      --whitelist-file wl.txt "dumps/raw-01-message.xml=ibi"
"""

import argparse
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

SYNTHETIC_TEXT = "Synthetic text"
SYNTHETIC_VALUE = "Synthetic value"

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")


class SanitizeError(Exception):
    """用法/环境/文件错误（退出码 2）。"""


def parse_args(argv):
    parser = argparse.ArgumentParser(
        description="uiautomator dump → 净化合成夹具（Wave6 C2 实战脚本参数化）")
    parser.add_argument(
        "inputs", nargs="+", metavar="PATH[=MARKER_RID]",
        help="输入 XML dump；每项可为 `路径` 或 `路径=页面标记rid`（文件名含 = 时用后者形式以外无解）")
    parser.add_argument(
        "--marker-rid", default=None,
        help="裸路径输入（不含 =marker）共用的页面标记 rid 后缀")
    parser.add_argument(
        "--whitelist-file", default=None,
        help="文本白名单文件：UTF-8，每行一条，空行与 # 注释忽略")
    parser.add_argument(
        "--allow", action="append", default=[], metavar="TEXT",
        help="内联追加白名单文本（可重复）")
    parser.add_argument(
        "--package", default="com.tencent.wework",
        help="目标窗口包名（默认：%(default)s）")
    parser.add_argument(
        "--value-rid", action="append", default=["cxt"], metavar="RID",
        help="值族 resource-id 后缀，命中者 text→Synthetic value（可重复，默认：cxt）")
    parser.add_argument(
        "-o", "--output-dir", default=None, metavar="DIR",
        help="输出目录（write 模式必填；--check-pii 模式忽略）")
    parser.add_argument(
        "--name", action="append", default=None, metavar="NAME",
        help="输出文件名（可重复，须与输入数 1:1；缺省=<输入stem>-sanitized.xml）")
    parser.add_argument(
        "--check-pii", action="store_true",
        help="只读关键词扫描模式：不写文件，命中退出码 1")
    parser.add_argument(
        "--keyword", action="append", default=[], metavar="KW",
        help="--check-pii 追加扫描关键词（可重复，不区分大小写子串）")
    args = parser.parse_args(argv)
    if not args.check_pii and not args.output_dir:
        parser.error("write 模式必须给 --output-dir（或改用 --check-pii 只读扫描）")
    if args.name is not None and len(args.name) != len(args.inputs):
        parser.error(f"--name 数量 {len(args.name)} != 输入数量 {len(args.inputs)}（须 1:1）")
    if args.keyword and not args.check_pii:
        parser.error("--keyword 仅在 --check-pii 模式下有效")
    return args


def load_whitelist(path):
    whitelist = set()
    for line_no, raw in enumerate(Path(path).read_text(encoding="utf-8-sig").splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if line in whitelist:
            raise SanitizeError(f"白名单文件 {path} 第 {line_no} 行重复：{line!r}")
        whitelist.add(line)
    return whitelist


def split_input(spec):
    """`路径` / `路径=页面标记rid` → (path, marker or None)。"""
    path, sep, marker = spec.rpartition("=")
    if sep and path:
        return path, marker
    return spec, None


def pick_active_root(hierarchy, package, marker_rid, src_label):
    """多窗口根选择：package 候选根中，命中页面标记 rid 的必须恰好 1 个。"""
    candidates = [n for n in list(hierarchy)
                  if n.tag == "node" and n.attrib.get("package") == package]
    hits = [n for n in candidates
            if any(x.attrib.get("resource-id", "").endswith("/" + marker_rid)
                   for x in n.iter("node"))]
    if len(hits) != 1:
        raise SanitizeError(
            f"{src_label}: 页面标记 {marker_rid!r} 命中 {len(hits)} 个 {package} 候选根（需恰好 1）")
    return hits[0]


def sanitize(root, whitelist, value_rids):
    """就地净化；返回 (替换 text 数, 值族替换数, desc 清空数)。"""
    text_hits = value_hits = desc_cleared = 0
    for node in root.iter("node"):
        attrs = node.attrib
        text = attrs.get("text", "")
        rid = attrs.get("resource-id", "")
        if any(rid.endswith("/" + v) for v in value_rids):
            if text:
                attrs["text"] = SYNTHETIC_VALUE
                value_hits += 1
        elif text and text not in whitelist:
            attrs["text"] = SYNTHETIC_TEXT
            text_hits += 1
        if attrs.get("content-desc"):
            attrs["content-desc"] = ""
            desc_cleared += 1
    return text_hits, value_hits, desc_cleared


def residual_scan(root, whitelist):
    """净化后残留检查：白名单外非空 text / 非空 content-desc（应恒为空）。"""
    problems = []
    for node in root.iter("node"):
        text = node.attrib.get("text", "")
        if text and text not in whitelist and text not in (SYNTHETIC_TEXT, SYNTHETIC_VALUE):
            problems.append(("residual-text", node.attrib.get("bounds", "?"), text))
        desc = node.attrib.get("content-desc", "")
        if desc:
            problems.append(("residual-desc", node.attrib.get("bounds", "?"), desc))
    return problems


def keyword_scan(root, keywords):
    """关键词扫描（不区分大小写子串）净化后的 text/content-desc。"""
    lowered = [kw.lower() for kw in keywords]
    hits = []
    for node in root.iter("node"):
        bounds = node.attrib.get("bounds", "?")
        for field in ("text", "content-desc"):
            value = node.attrib.get(field, "")
            for kw in lowered:
                if value and kw in value.lower():
                    hits.append((f"keyword:{field}", bounds, kw, value))
    return hits


def serialize(sanitized_root):
    body = ET.tostring(sanitized_root, encoding="unicode")
    return "<?xml version='1.0' encoding='utf-8'?>\n<hierarchy rotation=\"0\">\n  " + body + "\n</hierarchy>\n"


def process_one(src_path, marker_rid, args, whitelist):
    hierarchy = ET.parse(src_path).getroot()
    root = pick_active_root(hierarchy, args.package, marker_rid, src_path)
    text_hits, value_hits, desc_cleared = sanitize(root, whitelist, args.value_rid)
    residual = residual_scan(root, whitelist)
    return root, (text_hits, value_hits, desc_cleared), residual


def main(argv=None):
    args = parse_args(argv)
    try:
        whitelist = set(args.allow)
        if args.whitelist_file:
            whitelist |= load_whitelist(args.whitelist_file)
        if not whitelist:
            raise SanitizeError("白名单为空：需 --whitelist-file 或 --allow（空白名单会把全部非空 text 打成 Synthetic）")

        jobs = []
        for spec in args.inputs:
            path, marker = split_input(spec)
            if marker is None:
                if not args.marker_rid:
                    raise SanitizeError(f"输入 {path!r} 未带 =marker 且未提供 --marker-rid")
                marker = args.marker_rid
            jobs.append((Path(path), marker))

        failures = 0
        out_dir = Path(args.output_dir) if args.output_dir else None
        if out_dir is not None:
            out_dir.mkdir(parents=True, exist_ok=True)

        for index, (src, marker) in enumerate(jobs):
            root, counts, residual = process_one(str(src), marker, args, whitelist)
            if residual:
                # 净化后仍有残留 = 工具/口径缺陷，绝不落盘。
                for kind, bounds, value in residual:
                    print(f"RESIDUAL {src} {kind} bounds={bounds}", file=sys.stderr)
                raise SanitizeError(f"{src}: 净化后存在残留（不应发生），已中止")
            if args.check_pii:
                hits = keyword_scan(root, args.keyword)
                for kind, bounds, kw, value in hits:
                    # 不回显 value 原文（公开仓卫生）：只报字段/关键词/位置。
                    print(f"PII-HIT {src.name} {kind} bounds={bounds} keyword={kw!r}")
                if hits:
                    failures += 1
                else:
                    print(f"PII-CLEAN {src.name} marker={marker} text={counts[0]} value={counts[1]} desc={counts[2]}")
                continue
            name = args.name[index] if args.name else f"{src.stem}-sanitized.xml"
            target = out_dir / name
            target.write_text(serialize(root), encoding="utf-8", newline="\n")
            print(f"wrote {target} marker={marker} "
                  f"text->{SYNTHETIC_TEXT}x{counts[0]} value->{SYNTHETIC_VALUE}x{counts[1]} desc-cleared={counts[2]}")

        if args.check_pii:
            if failures:
                print(f"CHECK-PII: {failures}/{len(jobs)} 个文件命中关键词", file=sys.stderr)
                return 1
            print(f"CHECK-PII: {len(jobs)} 个文件扫描干净")
        else:
            print(f"DONE {len(jobs)} 个夹具 -> {out_dir}")
        return 0
    except SanitizeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2
    except (ET.ParseError, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

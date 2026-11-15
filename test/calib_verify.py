#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""净化夹具 / 实机 dump 逐断言结构复算器（CALIB provenance 收编，Wave7 L2 离线面）。

来源：Wave6 C2 实战脚本（2026-11-13 scratch `w6c2-verify-nav-runner.txt`）参数化提炼，
断言定义全部来自 JSON 文件——工具本身不内置任何页面 rid / 文本 / 绝对路径 / 真实姓名。

复算谓词（与 Wave6 C2 执行器校准口径一致）：
  - exists    ：selector 命中数 == expect（resource-id 后缀 + text 精确/包含 + class 精确，
                节点须带可解析 bounds）；可附 attrs 属性谓词（clickable/editable/...）；
  - ancestor  ：label selector 恰好命中后，自 label 向上 ≤maxDepth 层内找到
                resource-id 后缀 == ancestorRid 的祖行（可校验 ancestorClass）；
  - rightValue：label 命中 + 祖行（ancestorRid）后，在祖行子树内找 valueRid 节点中
                「几何右邻 + 垂直重叠」（v.left ≥ label.right 且 v.top < label.bottom
                且 v.bottom > label.top）的取值节点，命中数 == expect；
                requireText（默认 true）时取值节点还须非空 text。

报告默认不回显 text 原文（公开仓卫生），仅计数/bounds/rid；--show-text 可开。
退出码：0 = 全部 PASS；1 = 存在 FAIL；2 = 断言定义/环境错误。

断言定义 JSON 三种入口（与 docs/calib/README.md 草案一致）：
  1. 包装对象：{"assertions": [ ... ]}（推荐）；
  2. 裸数组：[ ... ]；
  3. 校准资产直接投喂：含 `_structuralAssertions`（v1 资产下划线约定）或
     `structuralAssertions`（v2 草案）键的对象——便于「资产即断言源」复算。
  断言对象：
      {"id": "chat-input-iu5", "kind": "exists", "fixture": "chat-chat-idle.xml",
       "selector": {"rid": "iu5"}, "expect": 1, "attrs": {"clickable": true}},
      {"id": "profile-name-row", "kind": "ancestor", "fixture": "raw-04-profile.xml",
       "selector": {"rid": "cxu", "text": "姓名"}, "ancestorRid": "j_f", "maxDepth": 6},
      {"id": "profile-name-value", "kind": "rightValue", "fixture": "raw-04-profile.xml",
       "selector": {"rid": "cxu", "text": "姓名"}, "ancestorRid": "j_f",
       "valueRid": "cxt", "expect": 1, "requireText": true}

用法示例：
  python -I test/calib_verify.py --fixtures-dir dumps --assertions assertions.json
"""

import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

KINDS = ("exists", "ancestor", "rightValue")


class DefinitionError(Exception):
    """断言定义/环境错误（退出码 2）。"""


def parse_args(argv):
    parser = argparse.ArgumentParser(
        description="净化夹具逐断言结构复算（Wave6 C2 实战脚本参数化）")
    parser.add_argument(
        "--assertions", required=True, metavar="JSON",
        help="断言定义 JSON 文件（结构见模块 docstring / docs/calib/README.md）")
    parser.add_argument(
        "--fixtures-dir", default=".", metavar="DIR",
        help="fixture 根目录（断言内 fixture 字段相对此目录解析；默认当前目录）")
    parser.add_argument(
        "--show-text", action="store_true",
        help="报告中回显节点 text 原文（默认关——公开仓卫生）")
    return parser.parse_args(argv)


def rid_suffix(rid):
    """`ith` → `/ith` 后缀；带 `/` 的值（完整 resource-id）原样做后缀。"""
    return rid if "/" in rid else "/" + rid


def bounds_of(node):
    nums = [int(x) for x in re.findall(r"\d+", node.attrib.get("bounds", ""))]
    return nums if len(nums) == 4 else None


def match_selector(node, selector):
    rid = node.attrib.get("resource-id", "")
    if not rid.endswith(rid_suffix(selector["rid"])):
        return False
    text = node.attrib.get("text", "")
    if "text" in selector and text != selector["text"]:
        return False
    if "contains" in selector and selector["contains"] not in text:
        return False
    if "class" in selector and node.attrib.get("class") != selector["class"]:
        return False
    return bounds_of(node) is not None


def find_matches(root, selector):
    return [n for n in root.iter("node") if match_selector(n, selector)]


def attr_ok(node, attrs):
    for key, expected in attrs.items():
        actual = node.attrib.get(key, "")
        if actual.lower() != str(expected).lower():
            return False
    return True


def parent_map(root):
    return {child: parent for parent in root.iter("node") for child in list(parent)}


def nearest_ancestor(label, parents, ancestor_rid, max_depth):
    suffix = rid_suffix(ancestor_rid)
    current, depth = label, 0
    while current in parents and depth < max_depth:
        current = parents[current]
        depth += 1
        if current.attrib.get("resource-id", "").endswith(suffix):
            return current, depth
    return None, depth


def right_overlap_values(row, label, value_rid):
    suffix = rid_suffix(value_rid)
    label_bounds = bounds_of(label)
    out = []
    for node in row.iter("node"):
        if not node.attrib.get("resource-id", "").endswith(suffix):
            continue
        box = bounds_of(node)
        if box is None:
            continue
        if box[0] >= label_bounds[2] and box[1] < label_bounds[3] and box[3] > label_bounds[1]:
            out.append(node)
    return out


def describe(node, show_text):
    detail = f"bounds={node.attrib.get('bounds', '?')} class={node.attrib.get('class', '?')}"
    if show_text:
        detail += f" text={node.attrib.get('text', '')!r}"
    return detail


def run_assertion(spec, fixtures, show_text):
    """返回 (passed: bool, detail: str)。"""
    kind = spec["kind"]
    selector = spec["selector"]
    expect = int(spec.get("expect", 1))
    fixture_name = spec.get("fixture")
    if not fixture_name:
        raise DefinitionError(f"断言 {spec.get('id', '?')}: 缺 fixture 字段")
    root, parents = fixtures(fixture_name)

    if kind == "exists":
        hits = find_matches(root, selector)
        attrs = spec.get("attrs") or {}
        passed_attrs = [n for n in hits if attr_ok(n, attrs)]
        detail = (f"fixture={fixture_name} rid={selector['rid']} 命中={len(hits)}"
                  f"{' 属性过滤后=' + str(len(passed_attrs)) if attrs else ''} 期望={expect}")
        if attrs:
            passed_attrs_desc = "；首命中 " + describe(passed_attrs[0], show_text) if passed_attrs else ""
            return len(passed_attrs) == expect, detail + passed_attrs_desc
        first = f"；首命中 {describe(hits[0], show_text)}" if hits else ""
        return len(hits) == expect, detail + first

    if kind == "ancestor":
        labels = find_matches(root, selector)
        if len(labels) != 1:
            return False, f"fixture={fixture_name} label 命中={len(labels)}（需恰好 1）"
        row, depth = nearest_ancestor(labels[0], parents, spec["ancestorRid"], int(spec.get("maxDepth", 6)))
        if row is None:
            return False, (f"fixture={fixture_name} label {describe(labels[0], show_text)} "
                           f"≤{spec.get('maxDepth', 6)} 层内无祖行 rid={spec['ancestorRid']}")
        expected_class = spec.get("ancestorClass")
        class_ok = expected_class is None or row.attrib.get("class") == expected_class
        detail = (f"fixture={fixture_name} 祖行 rid={spec['ancestorRid']} depth={depth} "
                  f"class={row.attrib.get('class', '?')}")
        return class_ok, detail + (f"（期望 class={expected_class}）" if expected_class and not class_ok else "")

    if kind == "rightValue":
        labels = find_matches(root, selector)
        if len(labels) != 1:
            return False, f"fixture={fixture_name} label 命中={len(labels)}（需恰好 1）"
        label = labels[0]
        row, depth = nearest_ancestor(label, parents, spec["ancestorRid"], int(spec.get("maxDepth", 6)))
        if row is None:
            return False, (f"fixture={fixture_name} label {describe(label, show_text)} "
                           f"≤{spec.get('maxDepth', 6)} 层内无祖行 rid={spec['ancestorRid']}")
        values = right_overlap_values(row, label, spec["valueRid"])
        require_text = bool(spec.get("requireText", True))
        ok_count = len(values) == expect
        ok_text = all(v.attrib.get("text") for v in values) if require_text else True
        value_desc = ";".join(
            f"[{v.attrib.get('text', '') if show_text else ('T' if v.attrib.get('text') else 'EMPTY')}]"
            f"{v.attrib.get('bounds', '?')}" for v in values)
        detail = (f"fixture={fixture_name} 祖行={spec['ancestorRid']}(d{depth}) "
                  f"值 rid={spec['valueRid']} 右邻+垂直重叠命中={len(values)} 期望={expect} "
                  f"值=[{value_desc}]")
        return ok_count and ok_text, detail + ("" if ok_text else "（存在空 text 取值）")

    raise DefinitionError(f"断言 {spec.get('id', '?')}: 未知 kind={kind!r}（可选：{KINDS}）")


COMMON_KEYS = {"id", "kind", "fixture", "selector"}
KIND_KEYS = {
    "exists": {"expect", "attrs"},
    "ancestor": {"ancestorRid", "ancestorClass", "maxDepth"},
    "rightValue": {"ancestorRid", "valueRid", "expect", "requireText", "maxDepth"},
}
SELECTOR_KEYS = {"rid", "text", "contains", "class"}


def validate(spec, index):
    if not isinstance(spec, dict) or not spec.get("id"):
        raise DefinitionError(f"assertions[{index}] 缺 id 或不是对象")
    if spec.get("kind") not in KINDS:
        raise DefinitionError(f"断言 {spec['id']}: kind 必须是 {KINDS} 之一")
    unknown = set(spec) - COMMON_KEYS - KIND_KEYS[spec["kind"]] \
        - {k for k in spec if k.startswith("_")}
    if unknown:
        # 与 RuleConfigParser 同纪律：未知键报错（尽早暴露拼写错误），`_` 前缀豁免。
        raise DefinitionError(f"断言 {spec['id']}: 未知键 {sorted(unknown)}")
    selector = spec.get("selector")
    if not isinstance(selector, dict) or not selector.get("rid"):
        raise DefinitionError(f"断言 {spec['id']}: selector 需为对象且含 rid")
    unknown_sel = set(selector) - SELECTOR_KEYS
    if unknown_sel:
        raise DefinitionError(f"断言 {spec['id']}: selector 未知键 {sorted(unknown_sel)}")
    for kind_field in (("ancestorRid",) if spec["kind"] == "ancestor"
                       else ("ancestorRid", "valueRid") if spec["kind"] == "rightValue"
                       else ()):
        if not spec.get(kind_field):
            raise DefinitionError(f"断言 {spec['id']}: kind={spec['kind']} 需要字段 {kind_field}")


def main(argv=None):
    args = parse_args(argv)
    try:
        doc = json.loads(Path(args.assertions).read_text(encoding="utf-8-sig"))
        if isinstance(doc, list):
            specs = doc
        elif isinstance(doc, dict):
            specs = (doc.get("assertions") or doc.get("_structuralAssertions")
                     or doc.get("structuralAssertions"))
        else:
            specs = None
        if not isinstance(specs, list) or not specs:
            raise DefinitionError(
                f"{args.assertions}: 需要非空 assertions 数组（或资产文件的 "
                f"_structuralAssertions/structuralAssertions 键）")
        for index, spec in enumerate(specs):
            validate(spec, index)

        cache = {}

        def fixtures(name):
            path = Path(args.fixtures_dir) / name
            if path not in cache:
                root = ET.parse(path).getroot()
                cache[path] = (root, parent_map(root))
            return cache[path]

        passed = 0
        for spec in specs:
            try:
                ok, detail = run_assertion(spec, fixtures, args.show_text)
            except (ET.ParseError, OSError) as exc:
                raise DefinitionError(f"断言 {spec['id']}: fixture 读取失败：{exc}")
            verdict = "PASS" if ok else "FAIL"
            print(f"{verdict} {spec['id']} {detail}")
            passed += 1 if ok else 0
        total = len(specs)
        print(f"SUMMARY {passed}/{total} passed")
        if passed != total:
            print(f" Gate: {total - passed} 条 FAIL", file=sys.stderr)
            return 1
        return 0
    except DefinitionError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2
    except (json.JSONDecodeError, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

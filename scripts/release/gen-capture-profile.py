#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
gen-capture-profile.py —— 把一份「已评审的采集校准档案」JSON 生成为产品变体（debug/release）可注入的 Kotlin 源目录。

【这是什么】
App 的采集装配（BundledCaptureProfiles）只认一份材料来源：档案包（目标版本 + RoomPageStructure + 签署）**连同**
描述档/复核记录的字节。本脚本把评审通过的参数（目标版本、会话标题、roomType、结构常数、证据哈希、有效期、签署者）
变成一个目录：
    <out>/kotlin/ReviewedCaptureProfileProvider.kt               交给 Gradle 的唯一源文件（提供者 + 装配位「有提供者」形态）
    <out>/material/message-text-original-profile.json            描述档（与 Kotlin 内嵌字节逐字节相同，便于离线核对）
    <out>/material/message-capture-review-<profileId>.json       复核记录
    <out>/PROFILE-SUMMARY.json                                    哈希/有效期/签署者一览（登记用）
然后：cd android && ./gradlew assembleRelease -PworktoolCaptureProfile=<out>/kotlin

【安全边界】带档案的产品包具备读取消息正文的前提（仍需服务端授权 + 设备本机同意）。正式启用前须所有者评审并登记
（docs/ops/CAPTURE-PROFILE.md）。不带属性的构建不编译本脚本的任何输出，产品默认行为逐字不变。

【用法】
  python3 scripts/release/gen-capture-profile.py --input <档案.json> --out <目录> [--max-validity-days 366] [--force]
  python3 scripts/release/gen-capture-profile.py --selftest
纯标准库；Python 3.8+；输出确定（同一输入 → 逐字节相同的输出；PROFILE-SUMMARY.json 不含生成时刻）。

【校验】本脚本把 App 侧会做的形状校验（MessageCaptureReviewValidator / CalibrationProvenanceSignOff /
CaptureProfileRegistry / OriginalApkTextTreeProfile.supportsList / BundledCaptureProfiles.descriptorAvailability）
在生成前先做一遍，任一不满足即报错、不落任何文件——不要生成一份「到设备上才发现装配被拒」的档案。
"""
from __future__ import annotations

import argparse
import copy
import datetime as dt
import hashlib
import json
import os
import re
import sys
import tempfile
import time
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

GENERATOR_VERSION = "1"
SCHEMA_VERSION = 1

REPO_ROOT = Path(__file__).resolve().parents[2]
TEMPLATE_PATH = REPO_ROOT / "android" / "app" / "capture-profile-template" / "ReviewedCaptureProfileProvider.kt.tmpl"
EXAMPLE_PATH = REPO_ROOT / "android" / "app" / "capture-profile-template" / "profile.example.json"

DESCRIPTOR_FILE = "message-text-original-profile.json"  # BundledCaptureProfiles.descriptor
REVIEW_FILE_PREFIX = "message-capture-review-"          # MessageCaptureReviewValidator.FILE_NAME_PREFIX
REVIEW_FILE_SUFFIX = ".json"
KOTLIN_DIR = "kotlin"
MATERIAL_DIR = "material"
KOTLIN_FILE = "ReviewedCaptureProfileProvider.kt"
SUMMARY_FILE = "PROFILE-SUMMARY.json"
DEFAULT_MAX_VALIDITY_DAYS = 366

# ---- 与 App 侧规则同值的常量（App 侧改了这里必须同步；漏同步会被带档案构建的单测暴露成非 READY）----
TARGET_PACKAGE = "com.tencent.wework"  # AccessibilityUiDriver.WETARGET_PACKAGE
ALGORITHM = "original-apk-received-text-subset-v1"  # OriginalApkTextTreeProfile.algorithm
SOURCE_HASHES: Dict[str, str] = {  # OriginalApkTextTreeProfile.sourceHashes（顺序即入包顺序）
    "j2.w.A_F": "bfe637615089b42d8e3504db577938f6d6c90336e534cff3b2f7e28fd22f023b",
    "r3.e0.z": "b2fa936809a41cae3655ca980190f37565a776c22e18d7eed3af8249ef2d73ba",
}
SUPPORTED_LIST_CLASSES = ("android.widget.ListView", "androidx.recyclerview.widget.RecyclerView")
PROFILE_ID_FORMAT = re.compile(r"[A-Za-z0-9_.:-]{1,128}")  # MessageCaptureReviewValidator.PROFILE_ID_FORMAT
HASH_FORMAT = re.compile(r"[0-9a-f]{64}")
CLASS_SHORT = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,63}")  # nonConversationWindowClasses：类名短名（与事件 className.substringAfterLast('.') 同口径）
MAX_EXCLUDED_WINDOW_CLASSES = 16
PLACEHOLDER_WORDS = {"todo", "tbd", "placeholder", "n/a", "na", "none", "null", "pending", "dummy", "fake"}
# 样例身份（profile.example.json）：文档 §0 规定样例不得原样进正式包——生成器默认拒绝，仅验收/演练可显式 --allow-sample-identity
SAMPLE_PROFILE_ID_PREFIX = "sample-"
SAMPLE_SIGNED_BY = "sample-signer"
ALLOW_SAMPLE_IDENTITY = False  # 由 --allow-sample-identity 置真
# MessageCollectionProfiles.ACTIVITIES 的同值镜像：已评审的会话页面 Activity 类名短名。按类名识别的分支先于排除集，
# 把它们写进 nonConversationWindowClasses 是死配置（生成时拦住，不让它出现在待签署的档案里）。
CONVERSATION_ACTIVITIES = ("ExternalGroupMessageListActivity", "ExternalWechatUserMessageListActivity", "MessageListActivity")
APP_VERSION_BUDGET = 128  # "name(code)" 的 UTF-8 预算
TITLE_BUDGET = 1024      # title 的字符数与 UTF-8 字节数预算
SIGNER_BUDGET = 128      # CalibrationProvenanceSignOff.of：signedBy 的 UTF-8 预算
MAX_MATERIAL_BYTES = 64 * 1024  # 描述档 / 复核记录各自的字节上限

# RoomPageStructure 的全部字段（与数据类声明同序）：(字段, 类型, 是否必填)。类型：
#   str / int / bool / str_list / str_or_null / int_or_null / class_short_set
STRUCTURE_FIELDS: Tuple[Tuple[str, str, bool], ...] = (
    ("expectedPackageName", "str", True),
    ("listClass", "str", True),
    ("bubbleContainerClass", "str", True),
    ("inboundMarkerClass", "str", True),
    ("bodyContainerClass", "str", True),
    ("bodyDepth", "int", True),
    ("mediaClass", "str", True),
    ("loadingClass", "str", True),
    ("senderStructureClass", "str", True),
    ("titleBarContainerClass", "str", True),
    ("displayTitleClass", "str", True),
    ("titleDepth", "int", True),
    ("roomType", "int", True),
    ("titleUtf8Budget", "int", True),
    ("placeholderTexts", "str_list", True),
    ("maxRows", "int", True),
    ("maxDepth", "int", True),
    ("maxNodes", "int", True),
    ("maxChildren", "int", True),
    ("displayTitleId", "str_or_null", False),
    ("windowStateEventIgnoresClass", "bool", False),
    ("nonConversationWindowClasses", "class_short_set", False),
    ("inboundAvatarClass", "str_or_null", False),
    ("bodyDepthWithAvatar", "int_or_null", False),
)
STRUCTURE_DEFAULTS: Dict[str, Any] = {
    "displayTitleId": None,
    "windowStateEventIgnoresClass": False,
    "nonConversationWindowClasses": [],
    "inboundAvatarClass": None,
    "bodyDepthWithAvatar": None,
}
# RoomPageStructure.SYNTHETIC_UNCALIBRATED 的同值镜像：合成草稿绝不能成为产品档案。
SYNTHETIC_UNCALIBRATED: Dict[str, Any] = {
    "expectedPackageName": "com.tencent.wework",
    "listClass": "android.widget.ListView",
    "bubbleContainerClass": "android.widget.RelativeLayout",
    "inboundMarkerClass": "android.widget.ImageView",
    "bodyContainerClass": "android.widget.RelativeLayout",
    "bodyDepth": 2,
    "mediaClass": "android.widget.ImageView",
    "loadingClass": "android.widget.ProgressBar",
    "senderStructureClass": "android.view.ViewGroup",
    "titleBarContainerClass": "android.widget.LinearLayout",
    "displayTitleClass": "android.widget.TextView",
    "titleDepth": 2,
    "roomType": 1,
    "titleUtf8Budget": 1024,
    "placeholderTexts": ["解析中"],
    "maxRows": 100,
    "maxDepth": 20,
    "maxNodes": 4096,
    "maxChildren": 200,
    "displayTitleId": None,
    "windowStateEventIgnoresClass": False,
    "nonConversationWindowClasses": [],
    "inboundAvatarClass": None,
    "bodyDepthWithAvatar": None,
}

TOP_KEYS = {"schemaVersion", "profileId", "target", "scope", "structure", "evidence", "validity", "signOff"}
TARGET_KEYS = {"packageName", "versionName", "versionCode"}
SCOPE_KEYS = {"title", "roomType"}
EVIDENCE_REQUIRED_KEYS = {"pageEvidenceSha256", "roomReaderEvidenceSha256"}
EVIDENCE_OPTIONAL_KEYS = {"pageEvidenceFile", "roomReaderEvidenceFile", "descriptorSha256"}
VALIDITY_KEYS = {"validFrom", "expiresAt"}
SIGNOFF_KEYS = {"signedBy", "signedAt", "version"}


class ProfileError(Exception):
    """输入不满足档案规则——不生成任何文件。"""


# ---------------------------------------------------------------- 生成器自身常量的自检

def check_embedded_constants(repo_root: Path) -> None:
    """本脚本镜像了 App 侧的几个常量（算法名、源哈希、目标包名）。生成前先验证形状，并在能找到 App 源码时
    逐字比对——2026-11-28 落地时就抓到过一次手抄少一位的源哈希（描述档会被设备判为 INVALID）。"""
    if not ALGORITHM.strip():
        raise ProfileError("生成器常量 ALGORITHM 为空")
    for key, value in SOURCE_HASHES.items():
        if not key.strip() or not HASH_FORMAT.fullmatch(value):
            raise ProfileError(f"生成器常量 SOURCE_HASHES[{key!r}] 不是 64 位小写 hex: {value!r}")
    if TARGET_PACKAGE != "com.tencent.wework":
        raise ProfileError("生成器常量 TARGET_PACKAGE 与 App 侧不符")
    app_src = repo_root / "android" / "app" / "src" / "main" / "java" / "cn" / "worktool" / "open" / "app"
    profile_kt = app_src / "OriginalApkTextTreeProfile.kt"
    driver_kt = app_src / "AccessibilityUiDriver.kt"
    events_kt = app_src / "MessageCollectionProfiles.kt"
    if app_src.is_dir():
        # 源码树在而文件不在（改名/移动）→ 必须报错而不是静默跳过：镜像常量可能已过期（2026-11-29 独立审计）。
        missing = [q.name for q in (profile_kt, driver_kt, events_kt) if not q.is_file()]
        if missing:
            raise ProfileError(f"App 源码目录存在但缺少 {missing}：无法逐字比对生成器常量（文件改名/移动了？同步生成器）")
    if profile_kt.is_file():
        text = profile_kt.read_text(encoding="utf-8")
        alg = re.search(r'const val algorithm\s*=\s*"([^"]+)"', text)
        pairs = re.findall(r'"([^"]+)"\s+to\s+"([0-9a-f]{64})"', text)
        if not alg or alg.group(1) != ALGORITHM:
            raise ProfileError("生成器常量 ALGORITHM 与 OriginalApkTextTreeProfile.algorithm 不一致（App 侧改了？同步生成器）")
        if pairs != list(SOURCE_HASHES.items()):
            raise ProfileError("生成器常量 SOURCE_HASHES 与 OriginalApkTextTreeProfile.sourceHashes 不一致（App 侧改了？同步生成器）")
    if events_kt.is_file():
        block = re.search(r"ACTIVITIES\s*=\s*setOf\(([^)]*)\)", events_kt.read_text(encoding="utf-8"))
        if not block or tuple(re.findall(r'"([^"]+)"', block.group(1))) != CONVERSATION_ACTIVITIES:
            raise ProfileError("生成器常量 CONVERSATION_ACTIVITIES 与 MessageCollectionProfiles.ACTIVITIES 不一致（App 侧改了？同步生成器）")
    if driver_kt.is_file():
        pkg = re.search(r'WETARGET_PACKAGE(?:\s*:\s*String)?\s*=\s*"([^"]+)"', driver_kt.read_text(encoding="utf-8"))
        if pkg and pkg.group(1) != TARGET_PACKAGE:
            raise ProfileError("生成器常量 TARGET_PACKAGE 与 AccessibilityUiDriver.WETARGET_PACKAGE 不一致")
    elif profile_kt.is_file() and f'"{TARGET_PACKAGE}"' not in profile_kt.read_text(encoding="utf-8") and TARGET_PACKAGE != "com.tencent.wework":
        raise ProfileError("生成器常量 TARGET_PACKAGE 可疑")


# ---------------------------------------------------------------- 小工具

def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    return sha256_bytes(path.read_bytes())


def has_short_cycle(value: str, max_cycle: int = 8) -> bool:
    """与 MessageCaptureReviewValidator.hasShortCycle 同语义：最小周期 <= max_cycle 的循环串（含全零）。"""
    n = len(value)
    if n % 2 != 0:
        return all(c == value[0] for c in value)
    for p in range(1, min(max_cycle, n // 2) + 1):
        if n % p != 0:
            continue
        block = value[:p]
        if all(value.startswith(block, i) for i in range(0, n, p)):
            return True
    return False


def classify_hash(value: Any, field: str) -> str:
    if not isinstance(value, str):
        raise ProfileError(f"{field} 必须是字符串")
    if value.strip() == "":
        raise ProfileError(f"{field} 为空串")
    if value.lower() in PLACEHOLDER_WORDS:
        raise ProfileError(f"{field} 为占位词")
    if len(value) == 64 and has_short_cycle(value.lower()):
        raise ProfileError(f"{field} 为短周期循环（伪装填充）")
    if not HASH_FORMAT.fullmatch(value):
        raise ProfileError(f"{field} 须为 64 位小写 hex（sha256）")
    return value


_ISO = re.compile(
    r"(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,6}))?(Z|[+-]\d{2}:\d{2})"
)


def parse_instant(value: Any, where: str) -> int:
    """带时区的 ISO-8601 或 epoch 毫秒整数 → epoch 毫秒。无时区的写法一律拒绝（避免本地时区歧义）。"""
    if isinstance(value, bool):
        raise ProfileError(f"{where} 类型非法: bool")
    if isinstance(value, int):
        if value < 0:
            raise ProfileError(f"{where} 不得为负: {value}")
        if value > 253_402_300_799_999:  # 9999-12-31T23:59:59.999Z
            raise ProfileError(f"{where} 超出可表示范围（年份 > 9999）")
        return value
    if isinstance(value, str):
        m = _ISO.fullmatch(value.strip())
        if not m:
            raise ProfileError(
                f"{where} 须为带时区的 ISO-8601（如 2026-11-28T00:00:00Z）或 epoch 毫秒整数: {value!r}"
            )
        y, mo, d, h, mi, s, frac, tz = m.groups()
        micro = int((frac or "0").ljust(6, "0"))
        if tz == "Z":
            offset = dt.timedelta(0)
        else:
            sign = 1 if tz[0] == "+" else -1
            offset = sign * dt.timedelta(hours=int(tz[1:3]), minutes=int(tz[4:6]))
        try:
            t = dt.datetime(int(y), int(mo), int(d), int(h), int(mi), int(s), micro, tzinfo=dt.timezone(offset))
        except ValueError as e:
            raise ProfileError(f"{where} 不是合法时刻: {value!r}（{e}）")
        return int(round(t.timestamp() * 1000))
    raise ProfileError(f"{where} 类型非法: {type(value).__name__}")


def iso_instant(ms: int) -> str:
    try:
        t = dt.datetime.fromtimestamp(ms / 1000, tz=dt.timezone.utc)
    except (OverflowError, OSError, ValueError) as e:
        raise ProfileError(f"时刻 {ms} 无法表示为 ISO-8601: {e}")
    text = t.strftime("%Y-%m-%dT%H:%M:%S")
    if t.microsecond:
        text += ".%06d" % t.microsecond
    return text + "Z"


def _no_duplicate_keys(pairs: List[Tuple[str, Any]]) -> Dict[str, Any]:
    seen: Set[str] = set()
    for key, _ in pairs:
        if key in seen:
            raise ProfileError(f"JSON 对象键重复: {key!r}")
        seen.add(key)
    return dict(pairs)


def _reject_constant(name: str) -> Any:
    raise ProfileError(f"JSON 含非法常量: {name}")


def load_json(path: Path) -> Dict[str, Any]:
    try:
        text = path.read_bytes().decode("utf-8")
    except OSError as e:
        raise ProfileError(f"读取失败: {path}（{e}）")
    except UnicodeDecodeError:
        raise ProfileError(f"不是合法 UTF-8: {path}")
    try:
        doc = json.loads(text, object_pairs_hook=_no_duplicate_keys, parse_constant=_reject_constant)
    except json.JSONDecodeError as e:
        raise ProfileError(f"JSON 语法错误: {path}: {e}")
    if not isinstance(doc, dict):
        raise ProfileError(f"根必须是 JSON 对象: {path}")
    return doc


def require_keys(obj: Dict[str, Any], allowed: set, where: str) -> None:
    unknown = sorted(k for k in obj if not k.startswith("_") and k not in allowed)
    if unknown:
        raise ProfileError(f"{where} 含未知字段: {', '.join(unknown)}")


def _field(obj: Dict[str, Any], key: str, where: str) -> Any:
    if key not in obj or obj[key] is None:
        raise ProfileError(f"{where}.{key} 缺失或为 null")
    return obj[key]


def as_obj(obj: Dict[str, Any], key: str) -> Dict[str, Any]:
    value = _field(obj, key, "")
    if not isinstance(value, dict):
        raise ProfileError(f"{key} 必须是对象")
    return value


def as_str(obj: Dict[str, Any], key: str, where: str) -> str:
    value = _field(obj, key, where)
    if not isinstance(value, str):
        raise ProfileError(f"{where}.{key} 必须是字符串")
    return value


def as_int(obj: Dict[str, Any], key: str, where: str) -> int:
    value = _field(obj, key, where)
    if isinstance(value, bool) or not isinstance(value, int):
        raise ProfileError(f"{where}.{key} 必须是整数（不接受小数/布尔）")
    if abs(value) > 2 ** 63 - 1:
        raise ProfileError(f"{where}.{key} 超出 Long 范围")
    return value


def as_bool(obj: Dict[str, Any], key: str, where: str) -> bool:
    value = _field(obj, key, where)
    if not isinstance(value, bool):
        raise ProfileError(f"{where}.{key} 必须是布尔")
    return value


def resolve_path(raw: str, repo_root: Path, where: str) -> Path:
    if not raw.strip():
        raise ProfileError(f"{where} 为空路径")
    p = Path(raw)
    return (p if p.is_absolute() else repo_root / p)


# ---------------------------------------------------------------- 校验 → 模型

def validate_structure(raw: Any, package_name: str, scope_room_type: int, title: str) -> Dict[str, Any]:
    if not isinstance(raw, dict):
        raise ProfileError("structure 必须是对象")
    require_keys(raw, {name for name, _, _ in STRUCTURE_FIELDS}, "structure")
    out: Dict[str, Any] = {}
    for name, kind, required in STRUCTURE_FIELDS:
        if name not in raw or raw[name] is None:
            if required:
                raise ProfileError(f"structure.{name} 缺失或为 null")
            out[name] = copy.deepcopy(STRUCTURE_DEFAULTS[name])
            continue
        value = raw[name]
        where = f"structure.{name}"
        if kind == "str":
            if not isinstance(value, str) or not value.strip():
                raise ProfileError(f"{where} 必须是非空字符串")
            out[name] = value
        elif kind == "int":
            if isinstance(value, bool) or not isinstance(value, int) or value < 1:
                raise ProfileError(f"{where} 必须是 >= 1 的整数")
            out[name] = value
        elif kind == "bool":
            if not isinstance(value, bool):
                raise ProfileError(f"{where} 必须是布尔")
            out[name] = value
        elif kind == "str_list":
            if not isinstance(value, list) or not value:
                raise ProfileError(f"{where} 必须是非空字符串数组")
            if any(not isinstance(x, str) or not x.strip() for x in value):
                raise ProfileError(f"{where} 含空白或非字符串元素")
            if len(set(value)) != len(value):
                raise ProfileError(f"{where} 含重复项")
            out[name] = list(value)
        elif kind == "str_or_null":
            if not isinstance(value, str) or not value.strip():
                raise ProfileError(f"{where} 必须是非空字符串或 null")
            out[name] = value
        elif kind == "int_or_null":
            if isinstance(value, bool) or not isinstance(value, int) or value < 1:
                raise ProfileError(f"{where} 必须是 >= 1 的整数或 null")
            out[name] = value
        elif kind == "class_short_set":
            if not isinstance(value, list) or len(value) > MAX_EXCLUDED_WINDOW_CLASSES:
                raise ProfileError(f"{where} 必须是不超过 {MAX_EXCLUDED_WINDOW_CLASSES} 项的字符串数组（可为空）")
            if any(not isinstance(x, str) or not CLASS_SHORT.fullmatch(x) for x in value):
                raise ProfileError(f"{where} 的每一项都必须是类名短名（不含包名点号与 $，如 WwMainActivity）")
            if len(set(value)) != len(value):
                raise ProfileError(f"{where} 含重复项")
            out[name] = list(value)
        else:  # pragma: no cover - 编程错误
            raise ProfileError(f"未知字段类型 {kind}")
    if out["expectedPackageName"] != package_name:
        raise ProfileError("structure.expectedPackageName 必须等于 target.packageName")
    if out["listClass"] not in SUPPORTED_LIST_CLASSES:
        raise ProfileError(f"structure.listClass 不受支持（须为 {' 或 '.join(SUPPORTED_LIST_CLASSES)}）")
    if out["roomType"] != scope_room_type:
        raise ProfileError("structure.roomType 必须等于 scope.roomType（注册表把读取器结构与复核记录绑定）")
    if (out["inboundAvatarClass"] is None) != (out["bodyDepthWithAvatar"] is None):
        raise ProfileError("structure.inboundAvatarClass 与 structure.bodyDepthWithAvatar 必须同时校准或同时为空")
    if out["nonConversationWindowClasses"] and not out["windowStateEventIgnoresClass"]:
        # 排除集只在「类名不可信」路径上被读取；开关关闭时它是死配置，却会出现在待签署的档案里误导评审。
        raise ProfileError("structure.nonConversationWindowClasses 只在 structure.windowStateEventIgnoresClass=true 时生效")
    dead = sorted(set(out["nonConversationWindowClasses"]) & set(CONVERSATION_ACTIVITIES))
    if dead:
        # 会话页面的 Activity 类名走「类名可信」分支（先于排除集判断），排除它们是死配置。
        raise ProfileError("structure.nonConversationWindowClasses 含已评审的会话页面类（死配置）: " + ", ".join(dead))
    if out == SYNTHETIC_UNCALIBRATED:
        raise ProfileError("structure 不得为合成草稿结构（RoomPageStructure.SYNTHETIC_UNCALIBRATED）")
    # 以下三条设备读取器运行时才会拒（SCOPE_UNCLEAR），但会让档案「装配 READY 却永不采集」——生成时就拦住。
    if out["maxDepth"] < out["titleDepth"]:
        raise ProfileError("structure.maxDepth 必须 >= structure.titleDepth（否则遍历永远到不了标题节点）")
    if out["titleUtf8Budget"] < len(title.encode("utf-8")):
        raise ProfileError("structure.titleUtf8Budget 必须 >= scope.title 的 UTF-8 字节数")
    if title in out["placeholderTexts"]:
        raise ProfileError("scope.title 不得是 structure.placeholderTexts 里的占位文本（页面会被整体拒绝）")
    return out


def descriptor_document(m: Dict[str, Any]) -> Dict[str, Any]:
    return {
        "schemaVersion": 1,
        "status": "reviewed-device-calibration",
        "algorithm": ALGORITHM,
        "sources": dict(SOURCE_HASHES),
        "target": {"packageName": m["package_name"], "versionName": m["version_name"], "versionCode": m["version_code"]},
    }


def review_document(m: Dict[str, Any]) -> Dict[str, Any]:
    return {
        "version": 1,
        "profileId": m["profile_id"],
        "descriptorSha256": m["descriptor_sha256"],
        "pageEvidenceSha256": m["page_sha"],
        "roomReaderEvidenceSha256": m["reader_sha"],
        "installedVersion": {"versionName": m["version_name"], "versionCode": m["version_code"]},
        "validity": {"validFrom": m["valid_from"], "expiresAt": m["expires_at"]},
        "scope": {
            "scopeKind": "display_title_class",
            "title": m["title"],
            "roomType": m["room_type"],
            "allowVisibleSnapshots": True,
            "allowSameTitleRooms": True,
        },
    }


def json_bytes(doc: Dict[str, Any]) -> bytes:
    return json.dumps(doc, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")


def build_model(profile: Dict[str, Any], repo_root: Path, now_ms: int, max_validity_days: int) -> Dict[str, Any]:
    """严格校验输入并产出规范化模型（含两份材料的字节与哈希）。任一规则不满足 → ProfileError。"""
    require_keys(profile, TOP_KEYS, "根对象")
    if profile.get("schemaVersion") != SCHEMA_VERSION or isinstance(profile.get("schemaVersion"), bool):
        raise ProfileError(f"schemaVersion 必须为 {SCHEMA_VERSION}")

    profile_id = as_str(profile, "profileId", "根对象")
    if not PROFILE_ID_FORMAT.fullmatch(profile_id):
        raise ProfileError("profileId 形状非法（须匹配 [A-Za-z0-9_.:-]{1,128}）")
    if len(profile_id.encode("utf-8")) > 128:
        raise ProfileError("profileId 超过 128 UTF-8 字节")
    if profile_id.startswith("lab-"):
        raise ProfileError("profileId 不得以 lab- 开头：lab 验收身份绝不能进产品档案")
    if ":" in profile_id:
        raise ProfileError("profileId 不得含 ':'：复核记录文件名 message-capture-review-<profileId>.json 在 Windows 上会变成备用数据流")

    target = as_obj(profile, "target")
    require_keys(target, TARGET_KEYS, "target")
    package_name = as_str(target, "packageName", "target")
    if package_name != TARGET_PACKAGE:
        raise ProfileError(f"target.packageName 只能是 {TARGET_PACKAGE}")
    version_name = as_str(target, "versionName", "target")
    version_code = as_int(target, "versionCode", "target")
    if not version_name.strip() or version_code < 1:
        raise ProfileError("target.versionName 不得为空白，target.versionCode 必须 >= 1")
    if len(f"{version_name}({version_code})".encode("utf-8")) > APP_VERSION_BUDGET:
        raise ProfileError(f'"versionName(versionCode)" 超过 {APP_VERSION_BUDGET} UTF-8 字节')

    scope = as_obj(profile, "scope")
    require_keys(scope, SCOPE_KEYS, "scope")
    title = as_str(scope, "title", "scope")
    if not title.strip() or len(title) > TITLE_BUDGET or len(title.encode("utf-8")) > TITLE_BUDGET:
        raise ProfileError(f"scope.title 不得为空白且不得超过 {TITLE_BUDGET} UTF-8 预算")
    room_type = as_int(scope, "roomType", "scope")
    if not 1 <= room_type <= 4:
        raise ProfileError("scope.roomType 须在 1..4")

    structure = validate_structure(_field(profile, "structure", "根对象"), package_name, room_type, title)

    evidence = as_obj(profile, "evidence")
    require_keys(evidence, EVIDENCE_REQUIRED_KEYS | EVIDENCE_OPTIONAL_KEYS, "evidence")
    page_sha = classify_hash(_field(evidence, "pageEvidenceSha256", "evidence"), "evidence.pageEvidenceSha256")
    reader_sha = classify_hash(_field(evidence, "roomReaderEvidenceSha256", "evidence"), "evidence.roomReaderEvidenceSha256")
    if page_sha == reader_sha:
        raise ProfileError("evidence.pageEvidenceSha256 与 evidence.roomReaderEvidenceSha256 不得相同（页面证据与读取器证据是不同工件）")
    for hash_key, file_key in (("pageEvidenceSha256", "pageEvidenceFile"), ("roomReaderEvidenceSha256", "roomReaderEvidenceFile")):
        if file_key in evidence:
            path = resolve_path(as_str(evidence, file_key, "evidence"), repo_root, f"evidence.{file_key}")
            if not path.is_file():
                raise ProfileError(f"evidence.{file_key} 指向的文件不存在: {path}")
            actual = sha256_file(path)
            if actual != evidence[hash_key]:
                raise ProfileError(f"evidence.{file_key} 的 sha256({actual}) 与 evidence.{hash_key}({evidence[hash_key]}) 不一致")

    validity = as_obj(profile, "validity")
    require_keys(validity, VALIDITY_KEYS, "validity")
    valid_from = parse_instant(_field(validity, "validFrom", "validity"), "validity.validFrom")
    expires_at = parse_instant(_field(validity, "expiresAt", "validity"), "validity.expiresAt")
    if expires_at <= valid_from:
        raise ProfileError("validity.expiresAt 必须晚于 validity.validFrom")
    if (expires_at - valid_from) > max_validity_days * 86_400_000:
        raise ProfileError(
            f"有效期 {(expires_at - valid_from) / 86_400_000:.1f} 天超过上限 {max_validity_days} 天（要延长请重新评审；可用 --max-validity-days 调整）"
        )
    if expires_at <= now_ms:
        raise ProfileError(f"有效期已过（expiresAt={iso_instant(expires_at)}，现在 {iso_instant(now_ms)}）")

    sign = as_obj(profile, "signOff")
    require_keys(sign, SIGNOFF_KEYS, "signOff")
    signed_by = as_str(sign, "signedBy", "signOff")
    if not signed_by.strip() or len(signed_by.encode("utf-8")) > SIGNER_BUDGET:
        raise ProfileError(f"signOff.signedBy 不得为空白且不得超过 {SIGNER_BUDGET} UTF-8 字节")
    signed_at = parse_instant(_field(sign, "signedAt", "signOff"), "signOff.signedAt")
    if signed_at <= 0:
        raise ProfileError("signOff.signedAt 必须大于 0")
    if signed_at > valid_from:
        raise ProfileError("signOff.signedAt 不得晚于 validity.validFrom（签署是有效期生效的前提）")
    sign_version = as_int(sign, "version", "signOff")
    if sign_version < 1:
        raise ProfileError("signOff.version 必须 >= 1")
    if not ALLOW_SAMPLE_IDENTITY and (
        profile_id.strip().casefold().startswith(SAMPLE_PROFILE_ID_PREFIX) or signed_by.strip().casefold() == SAMPLE_SIGNED_BY
    ):
        raise ProfileError(
            "样例身份（profileId 以 sample- 开头或 signedBy=sample-signer）不得进入产品档案：改成真实的档案 ID 与签署者；"
            "仅验收/演练可显式加 --allow-sample-identity"
        )

    m: Dict[str, Any] = {
        "profile_id": profile_id,
        "package_name": package_name,
        "version_name": version_name,
        "version_code": version_code,
        "title": title,
        "room_type": room_type,
        "structure": structure,
        "page_sha": page_sha,
        "reader_sha": reader_sha,
        "valid_from": valid_from,
        "expires_at": expires_at,
        "signed_by": signed_by,
        "signed_at": signed_at,
        "sign_version": sign_version,
    }
    descriptor = json_bytes(descriptor_document(m))
    m["descriptor_sha256"] = sha256_bytes(descriptor)
    if "descriptorSha256" in evidence and evidence["descriptorSha256"] != m["descriptor_sha256"]:
        raise ProfileError(
            "evidence.descriptorSha256（可选交叉核对）与按目标版本生成的描述档哈希不一致: "
            f"{evidence['descriptorSha256']} != {m['descriptor_sha256']}"
        )
    if m["descriptor_sha256"] in (page_sha, reader_sha):
        raise ProfileError("描述档哈希不得与页面/读取器证据哈希相同")
    m["descriptor_bytes"] = descriptor
    m["review_bytes"] = json_bytes(review_document(m))
    m["review_record_sha256"] = sha256_bytes(m["review_bytes"])
    for name, data in (("描述档", descriptor), ("复核记录", m["review_bytes"])):
        if len(data) > MAX_MATERIAL_BYTES:
            raise ProfileError(f"{name}超过 {MAX_MATERIAL_BYTES} 字节")
    return m


# ---------------------------------------------------------------- Kotlin 渲染

def kotlin_str(value: str) -> str:
    """Kotlin 普通字符串字面量（含引号）。"""
    out = []
    for ch in value:
        code = ord(ch)
        if ch == "\\":
            out.append("\\\\")
        elif ch == '"':
            out.append('\\"')
        elif ch == "$":
            out.append("\\$")
        elif ch == "\n":
            out.append("\\n")
        elif ch == "\r":
            out.append("\\r")
        elif ch == "\t":
            out.append("\\t")
        elif code < 0x20 or code == 0x7F:
            out.append("\\u%04x" % code)
        else:
            out.append(ch)
    return '"' + "".join(out) + '"'


def kotlin_raw(value: str) -> str:
    """Kotlin 原始字符串的正文（模板里已带三引号包裹；这里只转义 $，并拒绝会提前结束原始字符串的序列）。"""
    if '"""' in value:
        raise ProfileError('材料字节含 """，无法用 Kotlin 原始字符串承载')
    return value.replace("$", "${'$'}")


def comment_safe(value: str) -> str:
    return value.replace("*/", "* /").replace("/*", "/ *").replace("\n", " ").replace("\r", " ")


def _snake(name: str) -> str:
    return re.sub(r"(?<!^)(?=[A-Z])", "_", name).upper()


def structure_values(structure: Dict[str, Any]) -> Dict[str, str]:
    values: Dict[str, str] = {}
    for name, kind, _ in STRUCTURE_FIELDS:
        v = structure[name]
        key = "S_" + _snake(name)
        if kind == "str":
            values[key] = kotlin_str(v)
        elif kind == "int":
            values[key] = str(v)
        elif kind == "bool":
            values[key] = "true" if v else "false"
        elif kind == "str_list":
            values[key] = ", ".join(kotlin_str(x) for x in v)
        elif kind == "str_or_null":
            values[key] = "null" if v is None else kotlin_str(v)
        elif kind == "int_or_null":
            values[key] = "null" if v is None else str(v)
        elif kind == "class_short_set":
            values[key] = ", ".join(kotlin_str(x) for x in v)
    return values


_PLACEHOLDER = re.compile(r"\{\{([A-Z0-9_]+)\}\}")


def render(template: str, values: Dict[str, str]) -> str:
    """单遍替换：值里的 {{X}} 不会被二次替换；模板占位符与提供的值必须一一对应（防模板/生成器漂移）。"""
    in_template = set(_PLACEHOLDER.findall(template))
    if in_template != set(values):
        missing = sorted(in_template - set(values))
        extra = sorted(set(values) - in_template)
        raise ProfileError(f"模板占位符与生成器不一致：模板多出 {missing}，生成器多出 {extra}")
    return _PLACEHOLDER.sub(lambda m: values[m.group(1)], template)


def kotlin_values(m: Dict[str, Any], source_sha: str) -> Dict[str, str]:
    descriptor_text = m["descriptor_bytes"].decode("utf-8")
    review_text = m["review_bytes"].decode("utf-8")
    values: Dict[str, str] = {
        "SOURCE_JSON_SHA256": source_sha,
        "PROFILE_ID": comment_safe(m["profile_id"]),
        "TARGET_DISPLAY": comment_safe(f'{m["version_name"]}({m["version_code"]})'),
        "TITLE": comment_safe(m["title"]),
        "ROOM_TYPE": str(m["room_type"]),
        "PROFILE_ID_ESCAPED": kotlin_str(m["profile_id"]),
        "SIGNED_BY_ESCAPED": kotlin_str(m["signed_by"]),
        "SIGN_OFF_VERSION": str(m["sign_version"]),
        "SIGNED_AT_MILLIS": str(m["signed_at"]),
        "VERSION_NAME_ESCAPED": kotlin_str(m["version_name"]),
        "VERSION_CODE": str(m["version_code"]),
        "TITLE_ESCAPED": kotlin_str(m["title"]),
        "VALID_FROM_MILLIS": str(m["valid_from"]),
        "VALID_UNTIL_MILLIS": str(m["expires_at"]),
        "PAGE_EVIDENCE_SHA256": m["page_sha"],
        "ROOM_READER_EVIDENCE_SHA256": m["reader_sha"],
        "DESCRIPTOR_SHA256": m["descriptor_sha256"],
        "REVIEW_RECORD_SHA256": m["review_record_sha256"],
        "DESCRIPTOR_JSON": kotlin_raw(descriptor_text),
        "REVIEW_JSON": kotlin_raw(review_text),
    }
    values.update(structure_values(m["structure"]))
    return values


# ---------------------------------------------------------------- 生成

def review_file_name(profile_id: str) -> str:
    return f"{REVIEW_FILE_PREFIX}{profile_id}{REVIEW_FILE_SUFFIX}"


def generate(
    profile_path: Path,
    out: Path,
    repo_root: Path,
    now_ms: int,
    max_validity_days: int,
    template_path: Path = TEMPLATE_PATH,
    force: bool = False,
) -> Dict[str, Any]:
    profile = load_json(profile_path)
    source_sha = sha256_file(profile_path)
    check_embedded_constants(repo_root)
    m = build_model(profile, repo_root, now_ms, max_validity_days)
    try:
        template = template_path.read_text(encoding="utf-8")
    except OSError as e:
        raise ProfileError(f"读取 Kotlin 模板失败: {template_path}（{e}）")
    kotlin = render(template, kotlin_values(m, source_sha)).encode("utf-8")
    review_name = review_file_name(m["profile_id"])
    summary = {
        "schemaVersion": SCHEMA_VERSION,
        "generator": "scripts/release/gen-capture-profile.py",
        "generatorVersion": GENERATOR_VERSION,
        "sourceJsonSha256": source_sha,
        "profileId": m["profile_id"],
        "target": {"packageName": m["package_name"], "versionName": m["version_name"], "versionCode": m["version_code"]},
        "scope": {"scopeKind": "display_title_class", "title": m["title"], "roomType": m["room_type"]},
        "validity": {
            "validFrom": m["valid_from"],
            "expiresAt": m["expires_at"],
            "validFromIso": iso_instant(m["valid_from"]),
            "expiresAtIso": iso_instant(m["expires_at"]),
        },
        "signOff": {"signedBy": m["signed_by"], "signedAt": m["signed_at"], "signedAtIso": iso_instant(m["signed_at"]), "version": m["sign_version"]},
        "hashes": {
            "descriptorSha256": m["descriptor_sha256"],
            "reviewRecordSha256": m["review_record_sha256"],
            "pageEvidenceSha256": m["page_sha"],
            "roomReaderEvidenceSha256": m["reader_sha"],
        },
        "structure": m["structure"],
        "files": {
            "kotlin": f"{KOTLIN_DIR}/{KOTLIN_FILE}",
            "descriptor": f"{MATERIAL_DIR}/{DESCRIPTOR_FILE}",
            "reviewRecord": f"{MATERIAL_DIR}/{review_name}",
            "kotlinSha256": sha256_bytes(kotlin),
        },
        "gradleProperty": "worktoolCaptureProfile",
    }
    targets = [
        (Path(KOTLIN_DIR) / KOTLIN_FILE, kotlin),
        (Path(MATERIAL_DIR) / DESCRIPTOR_FILE, m["descriptor_bytes"]),
        (Path(MATERIAL_DIR) / review_name, m["review_bytes"]),
        (Path(SUMMARY_FILE), (json.dumps(summary, ensure_ascii=False, indent=2) + "\n").encode("utf-8")),
    ]
    if out.exists() and any(out.iterdir()) and not force:
        raise ProfileError(f"--out 目录非空: {out}（生成器只覆盖自己的 4 个文件；确认后加 --force）")
    for rel, data in targets:
        path = out / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
    return summary


def print_summary(summary: Dict[str, Any], out: Path) -> None:
    validity = summary["validity"]
    days = (validity["expiresAt"] - validity["validFrom"]) / 86_400_000
    hashes = summary["hashes"]
    kotlin_dir = os.path.abspath(str(out / KOTLIN_DIR))
    print(f"已生成产品采集校准档案目录: {out}")
    print(f"  profileId          : {summary['profileId']}")
    t = summary["target"]
    print(f"  target             : {t['versionName']}({t['versionCode']})")
    s = summary["scope"]
    print(f"  scope              : title={s['title']} roomType={s['roomType']}")
    print(f"  validity           : {validity['validFromIso']} .. {validity['expiresAtIso']}（{days:.0f} 天）")
    so = summary["signOff"]
    print(f"  signedBy / signedAt: {so['signedBy']} / {so['signedAtIso']}")
    print(f"  descriptorSha256   : {hashes['descriptorSha256']}   <- 服务端建授权时的 profileHash")
    print(f"  reviewRecordSha256 : {hashes['reviewRecordSha256']}")
    print(f"  page / reader      : {hashes['pageEvidenceSha256']} / {hashes['roomReaderEvidenceSha256']}")
    print(f"  输入 JSON sha256   : {summary['sourceJsonSha256']}")
    print(f"  Kotlin 源目录      : {kotlin_dir}")
    print("下一步（在 android/ 目录下；签名环境变量见 docs/ops/SIGNING.md）:")
    print(f"  ./gradlew assembleRelease -PworktoolCaptureProfile={kotlin_dir}")
    print(f"  ./gradlew :app:testDebugUnitTest -PworktoolCaptureProfile={kotlin_dir} --tests '*ProductCaptureProfile*'")
    print("产物核验: unzip -p app/build/outputs/apk/release/app-release.apk classes.dex | grep -a -c ReviewedCaptureProfileProvider")
    print("警示: 带档案的产品包具备读取消息正文的前提——入包前须所有者评审并登记（docs/ops/CAPTURE-PROFILE.md）。")


# ---------------------------------------------------------------- 自测

def _set(path: Sequence[str], value: Any) -> Callable[[Dict[str, Any]], None]:
    def mutate(p: Dict[str, Any]) -> None:
        d: Any = p
        for k in path[:-1]:
            d = d[k]
        d[path[-1]] = value
    return mutate


def _del(path: Sequence[str]) -> Callable[[Dict[str, Any]], None]:
    def mutate(p: Dict[str, Any]) -> None:
        d: Any = p
        for k in path[:-1]:
            d = d[k]
        del d[path[-1]]
    return mutate


def _same_reader_hash(p: Dict[str, Any]) -> None:
    p["evidence"].pop("roomReaderEvidenceFile")
    p["evidence"]["roomReaderEvidenceSha256"] = p["evidence"]["pageEvidenceSha256"]


def _synthetic_structure(p: Dict[str, Any]) -> None:
    p["scope"]["roomType"] = SYNTHETIC_UNCALIBRATED["roomType"]
    p["structure"] = copy.deepcopy(SYNTHETIC_UNCALIBRATED)


def _unknown_top_key(p: Dict[str, Any]) -> None:
    p["reviwer"] = "typo"


def _no_page_file(p: Dict[str, Any]) -> None:
    p["evidence"].pop("pageEvidenceFile", None)


def _short_cycle_hash(p: Dict[str, Any]) -> None:
    _no_page_file(p)  # 去掉文件交叉核对，让「短周期」规则独自承担拒绝
    p["evidence"]["pageEvidenceSha256"] = "ab" * 32


def _placeholder_hash(p: Dict[str, Any]) -> None:
    p["evidence"].pop("roomReaderEvidenceFile", None)
    p["evidence"]["roomReaderEvidenceSha256"] = "todo"


def _title_is_placeholder(p: Dict[str, Any]) -> None:
    p["scope"]["title"] = p["structure"]["placeholderTexts"][0]


def _negative_cases(example: Dict[str, Any]) -> List[Tuple[str, Callable[[Dict[str, Any]], None], str]]:
    """(名字, 变异, 该规则独有的报错片段)。片段必须是这条规则独有的——否则删掉规则后会被别的规则的报错遮蔽。"""
    real_page = example["evidence"]["pageEvidenceSha256"]
    other_fixture = "android/app/src/test/resources/capture/wecom-5_0_13-84802/group-chat-structure-probe.txt"
    return [
        ("profileId 用 lab- 前缀", _set(["profileId"], "lab-acceptance-x"), "不得以 lab- 开头"),
        ("profileId 形状非法", _set(["profileId"], "bad id!"), "profileId 形状非法"),
        ("profileId 含冒号", _set(["profileId"], "a:b"), "不得含 ':'"),
        ("未知顶层键", _unknown_top_key, "含未知字段"),
        ("schemaVersion 不支持", _set(["schemaVersion"], 2), "schemaVersion 必须为"),
        ("目标包名不是企微", _set(["target", "packageName"], "com.other.app"), "target.packageName 只能是"),
        ("versionCode < 1", _set(["target", "versionCode"], 0), "versionCode 必须 >= 1"),
        ("versionCode 为布尔", _set(["target", "versionCode"], True), "versionCode 必须是整数"),
        ("versionCode 超出 Long", _set(["target", "versionCode"], 2 ** 63), "超出 Long 范围"),
        ("versionName 空白", _set(["target", "versionName"], " "), "versionName 不得为空白"),
        ("标题空白", _set(["scope", "title"], "   "), "scope.title 不得为空白"),
        ("标题超预算", _set(["scope", "title"], "x" * (TITLE_BUDGET + 1)), "UTF-8 预算"),
        ("标题是占位文本", _title_is_placeholder, "占位文本"),
        ("标题超出结构的标题预算", _set(["structure", "titleUtf8Budget"], 2), "titleUtf8Budget 必须 >="),
        ("roomType 出界", _set(["scope", "roomType"], 5), "须在 1..4"),
        ("structure.roomType 与 scope 不一致", _set(["structure", "roomType"], 2), "structure.roomType 必须等于"),
        ("列表类不受支持", _set(["structure", "listClass"], "android.widget.ScrollView"), "listClass 不受支持"),
        ("遍历深度小于标题深度", _set(["structure", "maxDepth"], 5), "maxDepth 必须 >= structure.titleDepth"),
        ("合成草稿结构", _synthetic_structure, "合成草稿结构"),
        ("有头像类但无对应正文深度", _set(["structure", "bodyDepthWithAvatar"], None), "必须同时校准"),
        ("排除集含带包名的类名", _set(["structure", "nonConversationWindowClasses"], ["com.tencent.wework.launch.WwMainActivity"]), "类名短名"),
        ("排除集含非字符串", _set(["structure", "nonConversationWindowClasses"], [1]), "类名短名"),
        ("排除集含重复项", _set(["structure", "nonConversationWindowClasses"], ["WwMainActivity", "WwMainActivity"]), "structure.nonConversationWindowClasses 含重复项"),
        ("开关关闭却配置排除集", _set(["structure", "windowStateEventIgnoresClass"], False), "只在 structure.windowStateEventIgnoresClass=true"),
        ("排除集超过 16 项", _set(["structure", "nonConversationWindowClasses"], ["Excluded%d" % i for i in range(17)]), "字符串数组（可为空）"),
        ("排除集含嵌套类名 $", _set(["structure", "nonConversationWindowClasses"], ["WwMainActivity$1"]), "类名短名"),
        ("排除集是裸字符串", _set(["structure", "nonConversationWindowClasses"], "WwMainActivity"), "字符串数组（可为空）"),
        ("排除集含已评审的会话页面类", _set(["structure", "nonConversationWindowClasses"], ["MessageListActivity"]), "已评审的会话页面类（死配置）"),
        ("缺必填结构字段", _del(["structure", "titleDepth"]), "structure.titleDepth 缺失"),
        ("结构含未知字段", lambda p: p["structure"].__setitem__("roomTyp", 3), "structure 含未知字段"),
        ("哈希大写", _set(["evidence", "pageEvidenceSha256"], real_page.upper()), "小写 hex"),
        ("哈希短周期循环", _short_cycle_hash, "短周期"),
        ("哈希为占位词", _placeholder_hash, "占位词"),
        ("两份证据哈希相同", _same_reader_hash, "不得相同"),
        ("证据文件与哈希不一致", _set(["evidence", "pageEvidenceFile"], other_fixture), "不一致"),
        ("证据文件不存在", _set(["evidence", "pageEvidenceFile"], "no/such/file.txt"), "不存在"),
        ("有效期倒置", _set(["validity", "expiresAt"], "2026-11-01T00:00:00Z"), "必须晚于"),
        ("有效期超过上限", _set(["validity", "expiresAt"], "2028-01-01T00:00:00Z"), "上限"),
        ("validFrom 为负", _set(["validity", "validFrom"], -1), "不得为负"),
        ("时间无时区", _set(["validity", "validFrom"], "2026-11-28T00:00:00"), "ISO-8601"),
        ("时间超出表示范围", _set(["validity", "validFrom"], 10 ** 16), "超出可表示范围"),
        ("签署晚于有效期起点", _set(["signOff", "signedAt"], "2026-12-01T00:00:00Z"), "不得晚于 validity.validFrom"),
        ("签署时刻非正", _set(["signOff", "signedAt"], 0), "signedAt 必须大于 0"),
        ("签署者空白", _set(["signOff", "signedBy"], " "), "signedBy 不得为空白"),
        ("签署版本 < 1", _set(["signOff", "version"], 0), "signOff.version 必须 >= 1"),
        ("descriptorSha256 交叉核对不符", _set(["evidence", "descriptorSha256"], "0" * 64), "交叉核对"),
    ]


def selftest() -> int:
    global ALLOW_SAMPLE_IDENTITY
    ALLOW_SAMPLE_IDENTITY = True  # 自测以样例为输入：显式放行样例身份（下面另有一条负例验证默认是拒绝的）
    checks = 0
    negatives = 0

    def ok(condition: bool, what: str) -> None:
        nonlocal checks
        if not condition:
            raise ProfileError(f"selftest 断言失败: {what}")
        checks += 1

    example = load_json(EXAMPLE_PATH)
    now = parse_instant(example["validity"]["validFrom"], "example.validFrom")
    # 生成器常量必须与 App 源码逐字一致（2026-11-28 手抄少一位的源哈希就是这里漏掉的）；并把常量改坏一次确认会被拒绝。
    check_embedded_constants(REPO_ROOT)
    saved = SOURCE_HASHES["j2.w.A_F"]
    try:
        SOURCE_HASHES["j2.w.A_F"] = saved[:-1] + ("0" if saved[-1] != "0" else "1")
        try:
            with tempfile.TemporaryDirectory() as tmp4:
                generate(EXAMPLE_PATH, Path(tmp4) / "p4", REPO_ROOT, now, DEFAULT_MAX_VALIDITY_DAYS)  # 生成路径本身必须拒绝
                ok(not (Path(tmp4) / "p4").exists(), "生成路径对常量漂移 fail-closed 且不落文件")
        except ProfileError as e:
            ok("不一致" in str(e), f"生成路径对常量漂移 fail-closed: {e}")
            negatives += 1
        else:
            raise ProfileError("selftest 负例「生成路径不校验生成器常量」未被拒绝")
    finally:
        SOURCE_HASHES["j2.w.A_F"] = saved
    check_embedded_constants(REPO_ROOT)
    with tempfile.TemporaryDirectory() as tmp:
        out1 = Path(tmp) / "p1"
        out2 = Path(tmp) / "p2"
        s1 = generate(EXAMPLE_PATH, out1, REPO_ROOT, now, DEFAULT_MAX_VALIDITY_DAYS)
        s2 = generate(EXAMPLE_PATH, out2, REPO_ROOT, now, DEFAULT_MAX_VALIDITY_DAYS)
        review_name = review_file_name(s1["profileId"])
        expected = sorted([f"{KOTLIN_DIR}/{KOTLIN_FILE}", f"{MATERIAL_DIR}/{DESCRIPTOR_FILE}", f"{MATERIAL_DIR}/{review_name}", SUMMARY_FILE])
        files1 = sorted(str(p.relative_to(out1)).replace(os.sep, "/") for p in out1.rglob("*") if p.is_file())
        ok(files1 == expected, f"输出文件集合 {files1}")
        ok(s1 == s2, "两次生成的摘要一致")
        for rel in expected:
            ok((out1 / rel).read_bytes() == (out2 / rel).read_bytes(), f"确定性 {rel}")
        kotlin = (out1 / KOTLIN_DIR / KOTLIN_FILE).read_text(encoding="utf-8")
        ok("internal object ReviewedCaptureProfileProvider : ProductCaptureProfileProvider" in kotlin, "提供者实现接口")
        ok("internal object ProductCaptureProfileAssembly" in kotlin and "const val injected: Boolean = true" in kotlin, "装配位有提供者形态")
        ok(not re.search(r"\{\{[A-Z0-9_]+\}\}", kotlin.split("*/", 1)[1]), "Kotlin 正文无残留占位符")
        ok('nonConversationWindowClasses = setOf("WwMainActivity"),' in kotlin, "排除集渲染为 setOf(类名短名)")
        desc_file = (out1 / MATERIAL_DIR / DESCRIPTOR_FILE).read_bytes()
        review_file = (out1 / MATERIAL_DIR / review_name).read_bytes()
        embedded_desc = re.search(r'DESCRIPTOR_BYTES: ByteArray = """(.*?)"""\.toByteArray', kotlin, re.S)
        embedded_review = re.search(r'REVIEW_BYTES: ByteArray = """(.*?)"""\.toByteArray', kotlin, re.S)
        ok(embedded_desc is not None and embedded_desc.group(1).replace("${'$'}", "$").encode("utf-8") == desc_file, "内嵌描述档 = material 文件")
        ok(embedded_review is not None and embedded_review.group(1).replace("${'$'}", "$").encode("utf-8") == review_file, "内嵌复核记录 = material 文件")
        dsha, rsha = sha256_bytes(desc_file), sha256_bytes(review_file)
        ok(dsha == s1["hashes"]["descriptorSha256"] and f'const val DESCRIPTOR_SHA256 = "{dsha}"' in kotlin, "描述档哈希登记一致")
        ok(rsha == s1["hashes"]["reviewRecordSha256"] and f'const val REVIEW_RECORD_SHA256 = "{rsha}"' in kotlin, "复核记录哈希登记一致")
        descriptor = json.loads(desc_file.decode("utf-8"))
        ok(list(descriptor) == ["schemaVersion", "status", "algorithm", "sources", "target"], "描述档键集与顺序")
        ok(descriptor["status"] == "reviewed-device-calibration" and descriptor["sources"] == SOURCE_HASHES, "描述档状态与源哈希")
        review = json.loads(review_file.decode("utf-8"))
        ok(review["descriptorSha256"] == dsha and review["profileId"] == s1["profileId"], "复核记录登记描述档哈希")
        ok(review["scope"]["scopeKind"] == "display_title_class" and review["scope"]["allowVisibleSnapshots"] and review["scope"]["allowSameTitleRooms"], "复核记录范围")
        ok(len({dsha, rsha, review["pageEvidenceSha256"], review["roomReaderEvidenceSha256"]}) == 4, "四份哈希两两不同")
        ok(desc_file.decode("utf-8").endswith("}") and "\n" not in desc_file.decode("utf-8"), "材料为单行 JSON、无尾随换行")
        for hash_key, file_key in (("pageEvidenceSha256", "pageEvidenceFile"), ("roomReaderEvidenceSha256", "roomReaderEvidenceFile")):
            ok(sha256_file(REPO_ROOT / example["evidence"][file_key]) == example["evidence"][hash_key], f"样例 {hash_key} 绑定仓库夹具")
        ok('""""' not in kotlin and kotlin.count('"""') == 4, "Kotlin 里恰有两个三引号原始字符串（各一对）")
        body_without_raw = kotlin.replace('"""', "").replace('joinToString("")', "")
        ok('""' not in body_without_raw and body_without_raw.count('"') % 2 == 0, "字符串字面量引号配对、无相邻双引号")
        try:
            generate(EXAMPLE_PATH, out1, REPO_ROOT, now, DEFAULT_MAX_VALIDITY_DAYS)
            raise ProfileError("selftest 断言失败: 非空 --out 未被拒绝")
        except ProfileError as e:
            ok("--out 目录非空" in str(e), "非空 --out 被拒绝")
        generate(EXAMPLE_PATH, out1, REPO_ROOT, now, DEFAULT_MAX_VALIDITY_DAYS, force=True)
        ok(sorted(str(p.relative_to(out1)) for p in out1.rglob("*") if p.is_file()) == sorted(expected), "--force 覆盖后文件集合不变")

    def expect_reject(name: str, candidate: Dict[str, Any], clock: int, needle: str) -> None:
        nonlocal negatives
        try:
            build_model(candidate, REPO_ROOT, clock, DEFAULT_MAX_VALIDITY_DAYS)
        except ProfileError as e:
            if needle not in str(e):
                raise ProfileError(f"selftest 负例「{name}」的报错信息不含 {needle!r}: {e}")
            negatives += 1
            return
        raise ProfileError(f"selftest 负例「{name}」未被拒绝")

    for name, mutate, needle in _negative_cases(example):
        candidate = copy.deepcopy(example)
        mutate(candidate)
        expect_reject(name, candidate, now, needle)
    # 样例身份：默认拒绝，显式 --allow-sample-identity 才放行（本函数开头已放行，这里临时收回）
    ALLOW_SAMPLE_IDENTITY = False
    expect_reject("样例身份未获显式允许", copy.deepcopy(example), now, "样例身份")
    for nm, mutate, needle in (
        ("样例身份大小写变体", _set(["signOff", "signedBy"], "Sample-Signer"), "样例身份"),
        ("样例身份带尾空格", _set(["signOff", "signedBy"], "sample-signer "), "样例身份"),
        ("样例档案 ID 大小写变体", _set(["profileId"], "Sample-x"), "样例身份"),
    ):
        cand = copy.deepcopy(example)
        mutate(cand)
        expect_reject(nm, cand, now, needle)
    ALLOW_SAMPLE_IDENTITY = True
    # 有效期已过：时钟推进到 expiresAt 之后（单独一个时钟，不与上面的 now 共用）
    expect_reject(
        "有效期已过", copy.deepcopy(example), parse_instant(example["validity"]["expiresAt"], "expiresAt") + 1, "有效期已过",
    )
    # 转义覆盖：普通字符串里的 $ " \ 与控制字符、原始字符串里的 $、文件头注释里的 /* 与 */
    special = copy.deepcopy(example)
    special["scope"]["title"] = 'a$b"c\\d \x01 😀 {{TITLE}} /* x */'
    special["signOff"]["signedBy"] = 'rev$iewer "q" \\z'
    special["target"]["versionName"] = "5.0.13$"
    special["structure"]["nonConversationWindowClasses"] = []  # 空排除集必须渲染成合法的空 setOf()
    special["evidence"].pop("pageEvidenceFile")
    special["evidence"].pop("roomReaderEvidenceFile")
    Path(tmp, "in").mkdir(parents=True, exist_ok=True)  # 共享临时目录可能被外部清掉：写前重建
    special_path = Path(tmp, "in" , "special.json")
    special_path.write_text(json.dumps(special, ensure_ascii=False), encoding="utf-8")
    out3 = Path(tmp) / "p3"
    generate(special_path, out3, REPO_ROOT, now, DEFAULT_MAX_VALIDITY_DAYS)
    kt3 = (out3 / KOTLIN_DIR / KOTLIN_FILE).read_text(encoding="utf-8")
    ok(r'const val TITLE = "a\$b\"c\\d \u0001 😀 {{TITLE}} /* x */"' in kt3, "kotlin_str 转义 $ \" \\ 与控制字符")
    ok(r'const val SIGNED_BY = "rev\$iewer \"q\" \\z"' in kt3, "signedBy 转义")
    ok(r'val TARGET = TargetAppVersion("5.0.13\$",' in kt3, "versionName 转义")
    ok("nonConversationWindowClasses = setOf()," in kt3, "空排除集渲染为 setOf()")
    ok(r'''"a${'$'}b\"c\\d \u0001 😀 {{TITLE}} /* x */"''' in kt3, "kotlin_raw 只转义 $，JSON 转义原样保留")
    ok(kt3.count("{{TITLE}}") == 3, "值里的 {{TITLE}}（头注释 + 标题常量 + 复核记录）原样保留、不被二次替换")
    header = kt3[: kt3.index("\n */\npackage")]  # 只看文件头注释：字符串常量里的 /* 是合法的
    ok("/ * x * /" in header and "/*" not in header[2:] and "*/" not in header[2:], "文件头注释中和了嵌套注释符、只在末尾闭合")
    ok("\n */\npackage cn.worktool.open.app" in kt3, "文件头注释正常闭合")
    # 模板漂移：占位符多/少都要报错
    ok(set(_PLACEHOLDER.findall(TEMPLATE_PATH.read_text(encoding="utf-8"))) == set(kotlin_values(build_model(example, REPO_ROOT, now, DEFAULT_MAX_VALIDITY_DAYS), "0" * 64)), "模板占位符与生成器一一对应")

    print(f"SELFTEST OK: {checks} checks, {negatives} negative cases")
    return 0


# ---------------------------------------------------------------- 入口

def main(argv: Optional[Sequence[str]] = None) -> int:
    global ALLOW_SAMPLE_IDENTITY
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")  # type: ignore[attr-defined]
        except (AttributeError, ValueError):
            pass
    parser = argparse.ArgumentParser(
        prog="gen-capture-profile.py",
        description="生成产品变体（debug/release）可注入的「已评审采集校准档案」Kotlin 源目录（-PworktoolCaptureProfile=<out>/kotlin）。",
    )
    parser.add_argument("--input", help="档案 JSON（模板见 android/app/capture-profile-template/profile.example.json）")
    parser.add_argument("--out", help="输出目录（生成 kotlin/、material/、PROFILE-SUMMARY.json）")
    parser.add_argument("--repo-root", help=f"仓库根（evidence.*File 相对路径的基准；默认 {REPO_ROOT}）")
    parser.add_argument("--template", help=f"Kotlin 模板（默认 {TEMPLATE_PATH}）")
    parser.add_argument("--max-validity-days", type=int, default=DEFAULT_MAX_VALIDITY_DAYS, help=f"有效期上限（天，默认 {DEFAULT_MAX_VALIDITY_DAYS}）")
    parser.add_argument("--force", action="store_true", help="覆盖 --out 里生成器自己的文件")
    parser.add_argument("--selftest", action="store_true", help="用模板样例自测（生成/确定性/哈希/负例）")
    parser.add_argument(
        "--allow-sample-identity", action="store_true",
        help="显式允许样例身份（profileId 以 sample- 开头或 signedBy=sample-signer）——仅验收/演练；正式包不得使用",
    )
    args = parser.parse_args(argv)
    ALLOW_SAMPLE_IDENTITY = bool(args.allow_sample_identity)
    try:
        if args.selftest:
            return selftest()
        if not args.input or not args.out:
            parser.error("--input 与 --out 必填（或使用 --selftest）")
        repo_root = Path(args.repo_root).resolve() if args.repo_root else REPO_ROOT
        template = Path(args.template).resolve() if args.template else TEMPLATE_PATH
        if args.max_validity_days < 1:
            raise ProfileError("--max-validity-days 必须 >= 1")
        summary = generate(
            Path(args.input), Path(args.out), repo_root, int(time.time() * 1000), args.max_validity_days, template, args.force
        )
        print_summary(summary, Path(args.out))
        return 0
    except ProfileError as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

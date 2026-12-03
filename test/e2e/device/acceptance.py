#!/usr/bin/env python3
"""acceptance.py -- 真机指令自测验收：按计划经管理台接口逐条下发指令，轮询到终态，读回回执错误码，对照预期，落证据。

一条命令复跑（取代以前每次手点的取证）：
    WT_BASE=https://<server> WT_AT=<admin token> [WT_APT=<approver token>] WT_DEV=<deviceId> \\
    python3 test/e2e/device/acceptance.py test/e2e/device/plans/<plan>.json --out <evidence dir> [选项]

联网路径（2026-12-02 交接修正：此前默认关闭 TLS 校验、且可自动选唯一在线设备）：
  - 默认严格校验：系统 CA + 主机名。服务端用 lab CA 签发时用 `--ca`（不带值 = 仓库 lab CA，与 lab_main_pairing.py 同一文件）或 WT_CA=<PEM 路径>。
  - WT_BASE 不是 https 必须显式 `--insecure`；`--insecure` 与 `--ca` 互斥，并写进 results.json/summary.md（tls.verify=false）——出证据而不是出事故。
  - 含 WRITE 类型的计划必须显式给目标设备（--device 或 WT_DEV），不再自动选「唯一在线设备」；只读计划仍可自动选，但 results.json 记 deviceSource=auto。
  - WRITE 步骤带 pre/post 设备钩子时必须显式 --adb-serial（或 WT_ADB_SERIAL），钩子一律 `-s <serial>`；服务端目标设备与 ADB 目标设备都显式、都留痕。

计划 JSON：{"steps":[{"name":…, "type":N, "params":{…}, "expect":{"terminal":"succeeded","ec":0}|"any",
                     "approve":true|false, "pre":[[adb 参数…],…], "post":[[adb 参数…],…]}]}
  - expect 缺省 = {"terminal":"succeeded","ec":0}；写操作的「如实失败」用显式 expect 钉住（校准/闸未开时这是证据，不是回归）。
  - params 里的 "<T>" 在整次运行中替换成同一个时间戳（撤回要逐字匹配刚发的那条）。
  - pre/post 是设备侧复位动作（`adb <args…>`，数组里每个元素是一个参数；"sleep:N" 表示等待 N 秒），
    坐标是设备相关的，写在计划里并注明。

安全闸（默认最严，出证据而不是出事故）：
  - 破坏性/不可逆/会碰到测试群以外真人的类型硬拒（DENY），任何参数都不放行；
  - 写类型（WRITE）必须 --allow-writes；带会话名的参数必须命中 --allow-room；带人名的参数（含 @ 列表）必须命中 --allow-name；
    带 addMembers/removeMembers（拉人/踢人）的步骤一律硬拒；
  - L1/L2 审批：只有步骤写 "approve": true 且给了 WT_APT 才会决议，否则把 awaiting_approval 如实记为不达预期。
  - 设备离线直接退出；任何一发拿到 101003（设备被接管暂停）立即收班。
退出码：全部达预期 0，否则 1。证据：<out>/receipts/<cid>.json（全量指令文档）、<out>/results.json、<out>/summary.md。
"""
import argparse
import datetime
import json
import os
import re
import ssl
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

# 仓库 lab CA（与 lab_main_pairing.py 同一约定）：`--ca` 不带值时用它做信任锚；主机名仍按 WT_BASE 校验。
LAB_CA = Path(__file__).resolve().parents[3] / "android/app/src/labDebug/res/raw/ca_lab.crt"
TERMINAL = ("succeeded", "failed", "rejected", "cancelled", "expired")

# 绝不放行：不可逆（解散/删除/退群/清缓存/清队列）、会碰到测试群以外真人（加好友/待办/打卡/切换企业/批量）、
# 或已知「点击真实发生而回执恒败」的副作用型（212/219/234/236/244）。要跑这些只能改这个文件并过评审。
# 12-03 所有者放行：212（接受外部联系人申请，limit 兜底）、213（手机号加客户，号码须逐个 --allow-phone）进 WRITE；
# 222 打卡 / 237 清缓存不可逆 → 进 IRREVERSIBLE，另需 --allow-irreversible（所有者在场时给）。
# 12-03 所有者裁决 D1=③：203 走屏幕证据（上屏校验）适配器（设备端设置页显式开启后才装配）→ 进 WRITE，
# 接收会话须命中 --allow-room；设备未开开关时执行器仍 require-trusted-send-evidence 如实失败。
DENY = {229, 230, 234, 235, 236, 239, 240, 304}
IRREVERSIBLE = {222, 237}
# 首步闸恒败、零 UI 动作的「门取证」探针（所有者 12-01 放行 A 批）：需要 --allow-gates。
# 205/208/209/218=require-trusted-send-evidence；223=calibration-gate；243=require-calibrated-wechat。
GATED = {205, 208, 209, 218, 223, 243}
# 对测试群有可见写入、但可逆或只落在测试群内的类型：需要 --allow-writes。
# 2026-11-30 所有者裁决：「删除群/退群 → 先建群再删」放行：206 建群（selectList 走 --allow-name）、219 解散/244 退群
#（groupName 走 --allow-room，只能对 206 刚建的群）进 WRITE；删除好友（234/236）不做；其余危险项仍 DENY（见 R16 手册）。
# 12-01 所有者放行 B 批：220（校准闸在点「添加好友」之前 fail-closed）、221/227/228（止于占位选择器，不写入不发出）。
WRITE = {203, 204, 206, 207, 210, 211, 212, 213, 219, 220, 221, 224, 225, 226, 227, 228, 238, 244}
ROOM_KEYS = ("groupName", "targetRoom", "titleList", "groupNames", "chatRoomName", "receivedName", "memberName", "friendName", "name")
# 人名键(会碰到具体的人):必须命中 --allow-name。2026-11-30 独立审计:此前 addMembers/removeMembers/at/atList 不在任何名单里,
# 计划写 "removeMembers":["某某"] 只需 --allow-writes 就放行——与文件头「绝不放行测试群以外真人」自相矛盾。
NAME_KEYS = ("receivedName", "memberName", "friendName", "name", "addMembers", "removeMembers", "at", "atList", "personName", "userName",
             "selectList", "nameList")  # 206 建群拉人名单 / 205·227-230 接收人（审计二轮：此前不在任何名单）
# 含「踢人/拉人」参数的步骤一律硬拒:不可逆且直接作用到具体的人(验收脚本不碰)。
PEOPLE_MUTATING = {"removeMembers", "addMembers"}


def log(msg):
    print(f"[{datetime.datetime.now().strftime('%H:%M:%S')}] {msg}", flush=True)


def check_tls_options(ca=None, insecure=False):
    """联网前就能做的校验（dry-run 也跑）：--insecure 与 --ca 互斥；--ca 必须是存在的文件。"""
    if insecure and ca:
        raise SystemExit("--insecure 与 --ca 互斥：要么校验，要么明确不校验")
    if ca and not Path(ca).is_file():
        raise SystemExit(f"--ca/WT_CA 指向的文件不存在：{ca}")


def build_tls(ca=None, insecure=False):
    """返回 (SSLContext, 记录字典)。默认 CERT_REQUIRED + 主机名校验（系统 CA）；给 ca 则只信该文件；insecure 是显式退出。"""
    check_tls_options(ca, insecure)
    if insecure:
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        log("⚠ TLS 校验已关闭（--insecure）：凭据可被中间人截获；本次结果按 tls.verify=false 记录")
        return ctx, {"verify": False, "ca": None}
    if ca:
        path = Path(ca)
        ctx = ssl.create_default_context(cafile=str(path))
        return ctx, {"verify": True, "ca": str(path)}
    return ssl.create_default_context(), {"verify": True, "ca": "system"}


class Client:
    def __init__(self, base, admin, approver=None, tls=None):
        self.base, self.admin, self.approver = base.rstrip("/"), admin, approver
        self.tls = tls if tls is not None else build_tls()[0]

    def api(self, path, method="GET", body=None, tok=None, tries=4):
        last = None
        attempts = tries if method == "GET" else 1
        for k in range(attempts):
            req = urllib.request.Request(
                self.base + path, method=method,
                headers={"Authorization": "Bearer " + (tok or self.admin), "Content-Type": "application/json"},
                data=json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None)
            try:
                with urllib.request.urlopen(req, timeout=30, context=self.tls) as r:
                    raw = r.read()
                return json.loads(raw) if raw else {}
            except urllib.error.HTTPError as e:
                if e.code in (502, 503, 504, 429):  # 瞬时（主机过载/管线持久状态未确认/限速）：退避后重试
                    last = e
                    if k + 1 < attempts:
                        time.sleep(6 * (k + 1))
                    continue
                detail = ""
                try:
                    detail = e.read().decode("utf-8", "replace")
                except Exception:
                    pass
                return {"__http": e.code, "__body": detail[:400]}
            except OSError as e:  # 主机过载/握手超时：有界重试
                last = e
                if k + 1 < attempts:
                    time.sleep(5 * (k + 1))
        if isinstance(last, urllib.error.HTTPError):
            body = ""
            try:
                body = last.read().decode("utf-8", "replace")
            except Exception:
                pass
            return {"__http": last.code, "__body": body[:400]}
        return {"__http": 0, "__body": repr(last)[:400]}

    def device(self, dev):
        d = self.api("/api/v1/admin/devices")
        for x in d.get("devices", []) or []:
            if x.get("deviceId") == dev:
                return x
        return None

    def submit(self, dev, typ, params, approve, reason):
        body = {"target": dev, "type": typ, "params": dict(params, type=typ)}
        r = self.api("/api/v1/admin/commands", "POST", body)
        if isinstance(r, dict) and r.get("state") == "awaiting_approval" and approve and self.approver:
            aid = r.get("approvalId")
            if not aid:
                return r
            decision = self.api(f"/api/v1/admin/approvals/{aid}/decision", "POST",
                                {"decision": "approve", "approver": "wt-acceptance", "reason": reason}, tok=self.approver)
            if isinstance(decision, dict) and "__http" in decision:
                return decision
            if not isinstance(decision, dict) or decision.get("approvalId") != aid or decision.get("status") != "approved":
                return {"__http": 0, "__body": "审批响应未确认同一 approvalId 已通过；停止并核对审批记录"}
            log(f"  审批 {str(aid)[:8]} 已决议，带 approvalId 重交")
            body["approvalId"] = aid
            r = self.api("/api/v1/admin/commands", "POST", body)
        return r

    def poll(self, cid, limit):
        waited, delay, nf404, st = 0, 3, 0, ""
        while waited < limit:
            time.sleep(delay)
            waited += delay
            d = self.api(f"/api/v1/admin/commands/{cid}")
            if d.get("__http") == 404:
                nf404 += 1
                if nf404 >= 2:
                    return {"terminal": "vanished", "ec": None, "state": "gone", "doc": {}}
                continue
            nf404 = 0
            c = d.get("command") or {}
            st = c.get("state", "")
            if st in TERMINAL:
                res = d.get("results") or []
                ec = (res[0].get("payload", {}).get("errorCode") if res else None)
                if ec is None:
                    ec = c.get("errorCode")
                reason = ""
                for item in res:
                    p = item.get("payload") or {}
                    reason = p.get("errorReason") or p.get("reason") or p.get("message") or reason
                if not reason:
                    reason = c.get("errorReason") or c.get("reason") or ""
                return {"terminal": c.get("terminalState") or st, "ec": ec, "state": st, "reason": reason, "doc": d}
            if st == "execution_unknown":  # E17：不可知就是不可知，不再等
                return {"terminal": "execution_unknown", "ec": None, "state": st, "reason": "", "doc": d}
            delay = min(delay * 1.6, 20)
        return {"terminal": "poll_timeout", "ec": None, "state": st, "reason": "", "doc": {}}


def render(obj, stamp):
    if isinstance(obj, str):
        return obj.replace("<T>", stamp)
    if isinstance(obj, list):
        return [render(x, stamp) for x in obj]
    if isinstance(obj, dict):
        return {k: render(v, stamp) for k, v in obj.items()}
    return obj


def adb(adb_cmd, actions, serial=None):
    # 显式序列时每条钩子都 -s：避免多设备时钩子落到另一台机器（与服务端目标设备脱节）。
    prefix = [adb_cmd] + (["-s", serial] if serial else [])
    for act in actions:
        if isinstance(act, str) and act.startswith("sleep:"):
            time.sleep(float(act.split(":", 1)[1]))
            continue
        subprocess.run(prefix + [str(a) for a in act], capture_output=True, timeout=60)


def check_safety(step, args):
    typ = int(step["type"])
    name = step.get("name") or str(typ)
    if typ in DENY:
        raise SystemExit(f"拒绝：{name}（{typ}）在硬拒清单里（不可逆/会碰到测试群以外的人）——不放行")
    if typ in WRITE and not args.allow_writes:
        raise SystemExit(f"拒绝：{name}（{typ}）是写类型，需要 --allow-writes")
    if typ in IRREVERSIBLE and not getattr(args, "allow_irreversible", False):
        raise SystemExit(f"拒绝：{name}（{typ}）不可逆（真实打卡记录/清本地缓存），需要 --allow-irreversible")
    if typ in GATED and not args.allow_gates:
        raise SystemExit(f"拒绝：{name}（{typ}）是门取证探针（首步闸恒败），需要 --allow-gates")
    params = step.get("params", {})
    # 嵌套一层 friend.*（220/213 的目标在 friend 对象里，审计 12-01：此前不在任何名单 → 零闸放行）
    for fk, fv in (params.get("friend") or {}).items() if isinstance(params.get("friend"), dict) else []:
        params = dict(params)
        params["friend." + fk] = fv
    for k, v in params.items():
        key = k.split(".")[-1]
        if key in PEOPLE_MUTATING:
            raise SystemExit(f"拒绝：{name} 带 {key}（拉人/踢人，直接作用到具体的人且不可逆）——验收脚本不放行")
        is_phone = key == "phone" or k.endswith(".phone")
        if not is_phone and key not in ROOM_KEYS and key not in NAME_KEYS:
            continue
        vals = v if isinstance(v, list) else [v]
        for x in vals:
            if not isinstance(x, str):
                continue
            if key == "phone" or k.endswith(".phone"):
                if x not in args.allow_phone:
                    raise SystemExit(f"拒绝：{name} 的手机号 {x!r} 不在 --allow-phone 里")
            elif key in NAME_KEYS:
                if x not in args.allow_name:
                    raise SystemExit(f"拒绝：{name} 的人名 {x!r} 不在 --allow-name 里")
            elif x not in args.allow_room:
                raise SystemExit(f"拒绝：{name} 的会话名 {x!r} 不在 --allow-room 里")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("plan")
    ap.add_argument("--out", required=True)
    ap.add_argument("--allow-writes", action="store_true")
    ap.add_argument("--allow-gates", action="store_true", help="放行门取证探针（执行器首步闸恒败、零 UI 动作）")
    ap.add_argument("--allow-irreversible", action="store_true", help="放行不可逆型 222 打卡 / 237 清缓存（所有者在场时给；12-03 所有者放行）")
    ap.add_argument("--allow-room", action="append", default=[])
    ap.add_argument("--allow-name", action="append", default=[])
    ap.add_argument("--allow-phone", action="append", default=[], help="放行的手机号（213 用；须逐个显式给出）")
    ap.add_argument("--adb", default=os.environ.get("WT_ADB", "adb"))
    ap.add_argument("--device", default=os.environ.get("WT_DEV"), help="目标设备 ID（含 WRITE 类型的计划必填；不再自动选设备）")
    ap.add_argument("--adb-serial", default=os.environ.get("WT_ADB_SERIAL"), help="pre/post 钩子的 adb -s 序列（WRITE 步骤带钩子时必填）")
    ap.add_argument("--ca", nargs="?", const=str(LAB_CA), default=os.environ.get("WT_CA"),
                    help="TLS 信任锚 PEM；不带值 = 仓库 lab CA。默认系统 CA + 主机名校验")
    ap.add_argument("--insecure", action="store_true", help="关闭 TLS 校验（显式退出；非 https 的 WT_BASE 必须带此项；结果记 tls.verify=false）")
    ap.add_argument("--poll-max", type=int, default=330)
    ap.add_argument("--dry-run", action="store_true", help="只做安全检查与计划展开，不下发")
    ap.add_argument("--from", dest="step_from", type=int, default=1, help="从第几步开始（1 起；单次调用有时限时分段跑）")
    ap.add_argument("--to", dest="step_to", type=int, default=0, help="跑到第几步（含）；0 = 到最后")
    args = ap.parse_args()

    with open(args.plan, encoding="utf-8") as source:
        plan = json.load(source)
    steps = plan["steps"]
    total = len(steps)
    steps = steps[args.step_from - 1:(args.step_to if args.step_to else total)]
    if not steps:
        raise SystemExit(f"--from/--to 选不到任何步骤（计划共 {total} 步）")
    for s in steps:
        check_safety(s, args)
    # 目标设备与 ADB 序列必须在联网前显式给定：写类型不再「自动选唯一在线设备」；带设备钩子的写步骤必须钉住 adb 序列。
    writes = [s for s in steps if int(s["type"]) in WRITE]
    dev, dev_source = args.device, "explicit"
    if not dev:
        if writes:
            raise SystemExit(f"拒绝：计划含写类型（{', '.join(str(s['type']) for s in writes)}），必须用 --device 或 WT_DEV 显式指定目标设备")
        dev_source = "auto"
    serial = args.adb_serial
    hooked = [s for s in writes if s.get("pre") or s.get("post")]
    if hooked and not serial:
        raise SystemExit(f"拒绝：写类型步骤 {', '.join(str(s['type']) for s in hooked)} 带 pre/post 设备钩子，必须用 --adb-serial 或 WT_ADB_SERIAL 显式指定 adb 序列")
    check_tls_options(args.ca, args.insecure)
    stamp = datetime.datetime.now().strftime("%m%d-%H%M%S")
    out = os.path.abspath(args.out)
    print(f"计划 {os.path.basename(args.plan)}：第 {args.step_from}~{args.step_from + len(steps) - 1}/{total} 步，<T>={stamp}")
    print(f"目标设备 {'--device/WT_DEV=' + dev if dev else '自动（只读计划）'} · adb 钩子序列 {serial or '（未指定）'}")
    if args.dry_run:
        for s in steps:
            print("  ", s["type"], json.dumps(render(s.get("params", {}), stamp), ensure_ascii=False)[:140], "→", s.get("expect", {"terminal": "succeeded", "ec": 0}))
        return 0

    base = os.environ.get("WT_BASE")
    admin = os.environ.get("WT_AT")
    if not base or not admin:
        raise SystemExit("需要环境变量 WT_BASE 与 WT_AT（管理令牌只从环境读入，不写进仓库/证据）")
    if not base.lower().startswith("https://") and not args.insecure:
        raise SystemExit(f"拒绝：WT_BASE 不是 https（{base}），凭据会明文传输；确要如此必须显式 --insecure")
    tls, tls_record = build_tls(args.ca, args.insecure)
    cli = Client(base, admin, os.environ.get("WT_APT"), tls=tls)
    os.makedirs(os.path.join(out, "receipts"), exist_ok=True)
    if not dev:
        d = cli.api("/api/v1/admin/devices")
        on = [x for x in (d.get("devices") or []) if x.get("online") and str(x.get("deviceId", "")).startswith(("lab-", "wt-"))]
        if len(on) != 1:
            raise SystemExit(f"无法唯一确定在线设备（{len(on)} 台在线），请用 --device 指定")
        dev = on[0]["deviceId"]
    x = cli.device(dev) or {}
    if not x.get("online"):
        raise SystemExit(f"设备 {dev} 离线，退出")
    status = str(x.get("status") or x.get("state") or "")
    log(f"设备 {dev} 在线 status={status or '?'}")
    if "pause" in status.lower():
        raise SystemExit("设备处于暂停态：先在设备悬浮窗点「恢复」，再跑")

    rows, all_ok = [], True
    for i, s in enumerate(steps, args.step_from):
        name = s.get("name") or f"{s['type']}"
        expect = s.get("expect") or {"terminal": "succeeded", "ec": 0}
        params = render(s.get("params", {}), stamp)
        adb(args.adb, s.get("pre", []), serial)
        log(f"[{i}/{total}] {name} type={s['type']} {json.dumps(params, ensure_ascii=False)[:120]}")
        r = cli.submit(dev, int(s["type"]), params, bool(s.get("approve")), f"acceptance: {os.path.basename(args.plan)} / {name}")
        cid = (r or {}).get("commandId") or (r or {}).get("id") if isinstance(r, dict) else None
        if not cid:
            # 缺少可轮询的指令 ID 时，无法据此判断服务端是否已接收。
            res = {"terminal": "submit_failed", "ec": None,
                   "state": f"http {(r or {}).get('__http')}" if isinstance(r, dict) and "__http" in r else ((r or {}).get("state") if isinstance(r, dict) else str(r)[:80]),
                   "reason": ((r or {}).get("__body") or (r or {}).get("message") or (r or {}).get("error") or "") if isinstance(r, dict) else str(r),
                   "doc": {"submit": r}}
        elif isinstance(r, dict) and r.get("state") == "awaiting_approval":
            res = {"terminal": "awaiting_approval", "ec": None, "state": "awaiting_approval", "reason": "未决议（步骤未开 approve 或缺 WT_APT）", "doc": {"submit": r}}
        else:
            res = cli.poll(cid, args.poll_max)
        ok = expect == "any" or (res["terminal"] == expect.get("terminal") and (expect.get("ec") in (None, "any") or res["ec"] == expect.get("ec")))
        # 设备主界面「干跑」开关若开着：所有指令回 succeeded/0 但零 UI——不是达预期（审计 12-01）
        if ok and res["terminal"] == "succeeded" and re.search(r'"(device)?[dD]ryRun":\s*true', json.dumps(res.get("doc") or {}, ensure_ascii=False)):
            ok = False
            row_dry = "（设备处于干跑态！回执 succeeded 但零 UI，按不达预期记）"
            log("  ⚠ " + row_dry)
        stop = res["ec"] == 101003 or res["terminal"] in (
            "submit_failed", "execution_unknown", "poll_timeout", "vanished", "awaiting_approval",
        )
        if stop:
            ok = False
        all_ok = all_ok and ok
        if cid:
            json.dump(res.get("doc") or {}, open(os.path.join(out, "receipts", f"{cid}.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        row = {"i": i, "name": name, "type": s["type"], "cid": cid, "terminal": res["terminal"], "ec": res["ec"], "state": res["state"],
               "reason": (res.get("reason") or "")[:160], "expect": expect, "ok": ok, "params": params,
               "at": datetime.datetime.now().isoformat(timespec="seconds")}
        rows.append(row)
        log(f"  → {res['terminal']} ec={res['ec']} {('✓' if ok else '✗ 期望 ' + json.dumps(expect))} {row['reason'][:80]}")
        if not stop:
            adb(args.adb, s.get("post", []), serial)
        json.dump({"plan": os.path.basename(args.plan), "device": dev, "deviceSource": dev_source, "adbSerial": serial,
                   "base": base, "tls": tls_record, "stamp": stamp, "rows": rows, "allOk": all_ok},
                  open(os.path.join(out, "results.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        if stop:
            log("停止本批，保留当前现场与回执；恢复前核对服务端执行状态和设备控制权")
            break
        time.sleep(5)
    with open(os.path.join(out, "summary.md"), "w", encoding="utf-8") as f:
        f.write(f"# 真机指令验收 {os.path.basename(args.plan)}\n\n设备 `{dev}`（{'显式' if dev_source == 'explicit' else '自动选择'}） · 服务端 `{base}` · "
                f"TLS 校验 {'开（' + str(tls_record['ca']) + '）' if tls_record['verify'] else '**关（--insecure）**'} · "
                f"adb 钩子序列 `{serial or '-'}` · <T>={stamp} · 全部达预期：{'是' if all_ok else '否'}\n\n")
        f.write("| # | 步骤 | type | 终态 | ec | 达预期 | 原因/备注 |\n|---|---|---|---|---|---|---|\n")
        for r in rows:
            f.write(f"| {r['i']} | {r['name']} | {r['type']} | {r['terminal']} | {r['ec']} | {'✓' if r['ok'] else '✗'} | {r['reason'].replace('|', '/')} |\n")
    log(f"SUMMARY {'ALL OK' if all_ok else 'MISMATCH'} → {out}")
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())

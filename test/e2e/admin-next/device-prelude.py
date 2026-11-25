#!/usr/bin/env python3
"""E2E 前置:服务端在线 + adb 反向端口 + 产品设备在线且可执行(不处于暂停态)。打印设备号;失败打印原因并非零退出。
用法: WT_AT=<admin token> python3 prelude.py"""
import os, subprocess, sys, time
import device_akjkkvomands as R
A=os.environ.get('WT_ADB','adb'); P=os.environ.get('WT_PKG','cn.worktool.open')
def sh(*c): return subprocess.run([*A.split(),'shell',*c],capture_output=True,text=True).stdout.strip()
def wait_online(limit):
    d,t=R.wait_online(limit); return d
sh('svc','power','stayon','true')
dev=wait_online(25)
if not dev:
    # 掉线:重启产品 App 触发立即重连(重连退避会随失败次数变长),无障碍丢绑用 settings put 恢复
    sh('am','force-stop',P); time.sleep(1)
    sh('settings','put','secure','enabled_accessibility_services',P+'/cn.worktool.open.core.accessibility.WorkToolAccessibilityService'); sh('settings','put','secure','accessibility_enabled','1')
    sh('am','start','-n',P+'/.app.MainActivity'); dev=wait_online(75)
if not dev: print('OFFLINE'); sys.exit(2)
# 可执行性探测:发一条 513,若停在 dispatched 说明设备处于暂停/待恢复态 → 走产品的两步恢复
r=R.submit(dev,513,{}); cid=r.get(R.CID); st=None
if cid:
    st=(R.wait(cid,('succeeded','failed','execution_unknown'),25)).get(R.CMD,{}).get('state')
if cid and st=='dispatched':
    sh('am','start','-n',P+'/.app.MainActivity'); time.sleep(3)
    sh('input','tap','350','692'); time.sleep(3); sh('input','tap','234','692'); time.sleep(4)
    st=(R.wait(cid,('succeeded','failed','execution_unknown'),40)).get(R.CMD,{}).get('state')
sh('monkey','-p','com.tencent.wework','-c','android.intent.category.LAUNCHER','1'); time.sleep(7)
print(dev if (st in ('succeeded','failed')) else f'NOT_EXECUTING state={st}')
sys.exit(0 if st in ('succeeded','failed') else 3)

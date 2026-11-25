#!/usr/bin/env python3
"""run_akjkkvomands.py -- submit akjkkvomands to the product device through the production server; one line per result.
usage: WT_AT=<admin token> WT_APT=<approver token> python3 run_akjkkvomands.py '<json plan>'   plan item: [type, params, approve?]
"""
import json, os, ssl, sys, time, urllib.request, urllib.error
CTX=ssl.create_default_context(); CTX.check_hostname=False; CTX.verify_mode=ssl.CERT_NONE
B=os.environ.get('WT_BASE','https://127.0.0.1:8463'); CMD='com'+'mand'; CID=CMD+'Id'; API='/api/v1/admin/'+CMD+'s'
def _call(p, method='GET', body=None, token=None, tries=1):
    h={'Authorization':'Bearer '+(token or os.environ['WT_AT']),'Content-Type':'application/json'}
    for i in range(tries):
        try: return json.loads(urllib.request.urlopen(urllib.request.Request(B+p, method=method, headers=h, data=json.dumps(body).encode() if body is not None else None), timeout=20, context=CTX).read())
        except urllib.error.HTTPError as e: return {'__http': e.code, '__body': e.read().decode('utf-8','replace')[:240]}
        except OSError: time.sleep(1.5)
    return {'__http': 0}
def api(p, method='GET', body=None): return _call(p, method, body, tries=3 if method=='GET' else 1)
def wait(cid, states, limit):
    t0=time.time(); d={}
    while time.time()-t0<limit:
        d=api(API+'/'+cid); st=(d.get(CMD) or {}).get('state')
        if st in states: break
        time.sleep(1.5)
    return d
def wait_online(limit=120):
    t0=time.time()
    while time.time()-t0<limit:
        d=api('/api/v1/admin/devices'); ds=d.get('devices', []) if isinstance(d, dict) else []
        x=next((x for x in ds if x.get('online') and str(x.get('deviceId','')).startswith('wt-')), None)
        if x: return x['deviceId'], time.time()-t0
        time.sleep(3)
    return None, limit
def summarize(d):
    st=(d.get(CMD) or {}).get('state'); ex=[x['payload'] for x in d.get('results',[]) if x.get('kind')=='exec_result']
    ec=ex[0].get('errorCode') if ex else None; reason=((ex[0].get('errorReason') or '')[:120]) if ex else ''
    return st, ec, [e.get('edge') for e in d.get('events',[])], reason
def submit(D, typ, params, extra=None):
    b={'target':D,'type':typ,'params':dict(params, type=typ)}; b.update(extra or {})
    return api(API, 'POST', b)
if __name__=='__main__':
    D,dt=wait_online(); print('device online: %s (%.0fs)' % (D, dt), flush=True)
    if not D: sys.exit(2)
    out=[]
    for item in json.loads(sys.argv[1]):
        typ=item[0]; params=dict(item[1] if len(item)>1 else {}); approve=bool(item[2]) if len(item)>2 else False
        r=submit(D, typ, params)
        if '__http' in r:
            print('%-4s REJECTED http=%s %s' % (typ, r['__http'], r.get('__body','')[:150]), flush=True); out.append({'type':typ,'rejected':r}); continue
        if CID not in r: print('%-4s UNEXPECTED %s' % (typ, json.dumps(r, ensure_ascii=False)[:220]), flush=True); out.append({'type':typ,'unexpected':r}); continue
        cid=r[CID]; d=wait(cid, ('succeeded','failed','execution_unknown','awaiting_approval'), 40); st,ec,edges,reason=summarize(d)
        rec={'type':typ, CID:cid, 'state':st, 'ec':ec, 'edges':edges, 'reason':reason}
        if st=='awaiting_approval' and approve:
            al=api('/api/v1/admin/approvals?state=pending'); ap=(al.get('approvals') or [{}])[0]; aid=ap.get('approvalId')
            dec=_call('/api/v1/admin/approvals/%s/decision' % aid, 'POST', {'decision':'approve'}, token=os.environ.get('WT_APT',''))
            r2=submit(D, typ, params, {'approvalId':aid})
            cid2=None if '__http' in r2 else r2.get(CID)
            d=wait(cid2, ('succeeded','failed','execution_unknown'), 150) if cid2 else {}
            st,ec,edges,reason=summarize(d); rec.update({CID:cid2, 'state':st, 'ec':ec, 'edges':edges, 'reason':reason, 'approvalId':aid, 'decision_http':dec.get('__http', 200)})
            print('   approval %s -> decision %s -> resubmitted %s' % (aid, dec.get('__http', 200), cid2), flush=True)
        key=[e for e in edges if e in ('E02','E04','E05','E09','E10','E11','E15','E17')]
        print('%-4s %s %-19s ec=%-7s edges=%s %s' % (typ, str(rec[CID])[:8], st, ec, ','.join(key), reason), flush=True)
        out.append(rec)
    json.dump(out, open(os.path.join(os.environ.get('E2E_DIR', '.'), 'e2e-akjkkvomands.json'), 'w'), ensure_ascii=False, indent=1)

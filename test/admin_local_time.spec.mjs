import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import {spawnSync} from 'node:child_process';
const html=fs.readFileSync(new URL('../admin/index.html',import.meta.url),'utf8');
const fn=html.match(/function fmtMs\(ms\) \{[\s\S]*?\n\}/)[0];
const cases=[['UTC','2026-11-09T01:02:03Z','2026-11-09 01:02:03 UTC+00:00'],['Asia/Singapore','2026-11-08T20:02:03Z','2026-11-09 04:02:03 UTC+08:00'],['America/New_York','2026-01-09T01:02:03Z','2026-01-08 20:02:03 UTC-05:00'],['America/New_York','2026-07-09T01:02:03Z','2026-07-08 21:02:03 UTC-04:00'],['Asia/Kathmandu','2026-11-09T01:02:03Z','2026-11-09 06:47:03 UTC+05:45']];
for(const [TZ,iso,expected] of cases){const p=spawnSync(process.execPath,['-e',fn+';process.stdout.write(fmtMs('+Date.parse(iso)+'));'],{env:{...process.env,TZ},encoding:'utf8'});assert.equal(p.status,0,p.stderr);assert.equal(p.stdout,expected);}
const ctx=vm.createContext({});vm.runInContext(fn,ctx);
for(const value of [undefined,null,'', ' ',false,true,{},[],NaN,Infinity,'bad',1e20,0]) assert.equal(ctx.fmtMs(value),'—',String(value));
assert.equal(ctx.fmtMs('1762650123000'),ctx.fmtMs(1762650123000));
assert.ok(!html.includes('全部为合成数据'));
assert.ok(!html.includes('未连接真实服务'));
assert.ok(html.includes('业务机器人绑定'));
assert.ok(html.includes('配对时间未上报'));
console.log('PASS local timestamps: UTC, UTC+8, negative offset, DST, fractional offset, missing/invalid; status copy');

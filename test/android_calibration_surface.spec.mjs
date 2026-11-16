// Offline source-surface guard only. Merged-manifest/APK inspection and device state are separate.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import test from 'node:test';
const root=fileURLToPath(new URL('../',import.meta.url));
function walk(dir){return fs.readdirSync(dir,{withFileTypes:true}).flatMap(e=>{
 if(e.isDirectory() && new Set(['build','.gradle','.git','.kotlin','node_modules']).has(e.name))return [];
 const f=path.join(dir,e.name);return e.isDirectory()?walk(f):[f];
});}
function manifestSafe(text){
 const xml=text.replace(/<!--[\s\S]*?-->/g,'');
 return !/P0cSnapshotReceiver|cn\.worktool\.open\.app\.action\.P0C_/i.test(xml);
}
function sourceSafe(text){return !/\b(?:class|object)\s+P0cSnapshotReceiver\b/.test(text);}
function code(text){return text.replace(/\/\*[\s\S]*?\*\//g,'').replace(/\/\/[^\r\n]*/g,'');}
function syntheticConsumer(text){return /\bMessageRoomReader\s*\.\s*(?:readRoom|asApprovedReadRoom|asApprovedReadRoomForTest)\s*\(|\bRoomPageStructure\s*\.\s*SYNTHETIC_UNCALIBRATED|\bMessageCaptureReviewValidator\s*\.\s*validate\s*\(/.test(code(text));}
// Inspect checked-in source sets of every Android module, including variant manifests.
const trackedSources=[];
for(const module of walk(path.join(root,'android')).filter(f=>path.basename(f)==='AndroidManifest.xml' && f.includes(`${path.sep}src${path.sep}`) && !f.includes(`${path.sep}build${path.sep}`)))trackedSources.push(module);
const appFiles=walk(path.join(root,'android','app','src'));
test('no temporary calibration receiver or action in any source manifest',()=>{
 assert.ok(trackedSources.length>=2,'must inspect real variant/module source manifests');
 for(const f of trackedSources)assert.ok(manifestSafe(fs.readFileSync(f,'utf8')),path.relative(root,f));
});
test('temporary receiver implementation is absent from Android source variants',()=>{
 const sources=walk(path.join(root,'android')).filter(f=>/\.(?:kt|java)$/.test(f) && f.includes(`${path.sep}src${path.sep}`) && !f.includes(`${path.sep}build${path.sep}`));
 assert.ok(sources.length>0);
 for(const f of sources){assert.notEqual(path.basename(f).replace(/\.(kt|java)$/,''),'P0cSnapshotReceiver',path.relative(root,f));assert.ok(sourceSafe(fs.readFileSync(f,'utf8')),path.relative(root,f));}
});

test('empty reviewed bundle keeps production calibration off before target or asset access',()=>{
 const app=path.join(root,'android','app','src','main');
 const java=path.join(app,'java','cn','worktool','open','app');
 const src=code(fs.readFileSync(path.join(java,'BundledCaptureProfiles.kt'),'utf8'));
 const descriptor=JSON.parse(fs.readFileSync(path.join(app,'assets','message-text-original-profile.json'),'utf8'));
 assert.equal(descriptor.status,'uncalibrated-production-disabled');
 assert.match(src,/private val reviewed:\s*BundledCaptureProfile\?\s*=\s*null/);
 assert.equal((src.match(/\breviewed\s*(?::\s*BundledCaptureProfile\?)?\s*=/g)||[]).length,1);
 assert.match(src,/fun load\(context:\s*Context,\s*clock:\s*\(\)\s*->\s*Long\):\s*CaptureProfileLoad\s*=\s*load\(reviewed,/);
 const start=src.indexOf('internal fun load(');
 assert.ok(start>=0);
 const loader=src.slice(start);
 const empty=loader.search(/bundle\s*\?:\s*return CaptureProfileLoad\(CaptureProfileAvailability\.MISSING\)/);
 const installed=loader.indexOf('installed()');
 const asset=loader.indexOf('loadAsset(descriptor)');
 assert.ok(empty>=0 && installed>empty && asset>installed,'empty bundle must stop before target or asset access');
});
test('only the reviewed registry can bind the room reader and validator',()=>{
 const java=path.join(root,'android','app','src','main','java','cn','worktool','open','app');
 const registry=path.join(java,'CaptureProfileRegistry.kt');
 const definitions=new Set(['MessageRoomReader.kt','MessageCaptureReviewValidator.kt'].map(name=>path.join(java,name)));
 const candidates=appFiles.filter(f=>/\.(kt|java)$/.test(f) && !/(?:^|[\\/])(?:test|androidTest|testFixtures)(?:[\\/])/.test(f));
 const uses=[
  /\bMessageCaptureReviewValidator\s*\.\s*validate\(\s*reviewBytes\s*\)/,
  /\broomReader\s*==\s*RoomPageStructure\s*\.\s*SYNTHETIC_UNCALIBRATED\s*\)\s*return InstallResult\.Rejected\(Rejection\.SYNTHETIC_SPEC_FOR_REAL_PROVENANCE\)/,
  /\bMessageRoomReader\s*\.\s*asApprovedReadRoom\(\s*entry\.roomReaderSpec,\s*VerifiedRoom\(entry\.approval\.title,\s*entry\.approval\.roomType\),\s*\)/,
 ];
 for(const f of candidates){
  if(definitions.has(f))continue;
  let src=code(fs.readFileSync(f,'utf8'));
  if(f===registry){
   for(const allowed of uses){
    assert.match(src,allowed);
    src=src.replace(allowed,'');
   }
  }
  assert.ok(!syntheticConsumer(src),path.relative(root,f));
 }

 const approved=code(fs.readFileSync(registry,'utf8'));
 const installStart=approved.indexOf('fun install(');
 const reviewStart=approved.indexOf('fun review(',installStart);
 assert.ok(installStart>=0 && reviewStart>installStart);
 assert.match(approved.slice(installStart,reviewStart),/val validation = MessageCaptureReviewValidator\.validate\(reviewBytes\)/);
 const selectStart=approved.indexOf('fun select(');
 const activate=approved.indexOf('entry.state = State.ACTIVE',selectStart);
 assert.ok(selectStart>=0 && activate>selectStart);
 const authorization=approved.slice(selectStart,activate);
 assert.match(authorization,/if \(entry\.state != State\.REVIEWED\) return false/);
 assert.match(authorization,/if \(entry\.provenance != Provenance\.DEVICE_CALIBRATED\) \{[\s\S]*?return false\s*\}/);
 assert.match(authorization,/if \(signOff == null \|\| !signOff\.binds\(\s*entry\.approval\.profileId,\s*entry\.identity\.assetSha256,\s*entry\.approval\.reviewRecordSha256,\s*entry\.roomReaderSpec,\s*\)\s*\) \{[\s\S]*?return false\s*\}/);
 assert.match(authorization,/if \(!\(entry\.approval\.validFrom <= now && now < entry\.approval\.expiresAt\)\) \{[\s\S]*?return false\s*\}/);
 assert.match(authorization,/if \(signOff\.signedAtMillis > now\) \{[\s\S]*?return false\s*\}/);

 const activeStart=approved.indexOf('fun activeProfile(');
 const use=approved.indexOf('MessageRoomReader.asApprovedReadRoom(',activeStart);
 assert.ok(activeStart>activate && use>activeStart);
 const active=approved.slice(activeStart,use);
 assert.match(active,/entries\.values\.singleOrNull \{ it\.state == State\.ACTIVE \} \?: return null/);
 assert.match(active,/entry\.activation \?: return null/);
 assert.match(active,/if \(!isCurrent\(entry, activation\)\) return null/);
 const currentStart=approved.indexOf('private fun isCurrent(');
 const nextDeclaration=approved.indexOf('class ActiveCaptureProfile(',currentStart);
 assert.ok(currentStart>use && nextDeclaration>currentStart);
 const current=approved.slice(currentStart,nextDeclaration);
 assert.match(current,/if \(entry\.state != State\.ACTIVE \|\| entry\.activation !== activation\) return false/);
 assert.equal([...current.matchAll(/\bclock\(\)/g)].length,1);
 assert.match(current,/val now = clock\(\)\s+val signOffCurrent = entry\.signOff\?\.let \{ it\.signedAtMillis <= now \} == true/);
 assert.match(current,/if \(signOffCurrent && now in entry\.approval\.validFrom until entry\.approval\.expiresAt\) return true\s+entry\.state = State\.REVIEWED\s+entry\.activation = null\s+record\([^\n]+\)\s+return false/);
});
test('guards reject exported, disabled, explicit class and copied synthetic regressions',()=>{
 for(const exported of ['true','false'])assert.equal(manifestSafe(`<receiver android:name=".P0cSnapshotReceiver" android:exported="${exported}"/>`),false);
 assert.equal(manifestSafe('<action android:name="cn.worktool.open.app.action.P0C_CLICK_HASH"/>'),false);
 assert.equal(sourceSafe('class P0cSnapshotReceiver : BroadcastReceiver() {}'),false);
 assert.equal(syntheticConsumer('val reader = MessageRoomReader.asApprovedReadRoom(RoomPageStructure.SYNTHETIC_UNCALIBRATED.copy())'),true);
 assert.equal(syntheticConsumer('MessageCaptureReviewValidator.validate(bytes)'),true);
 assert.equal(manifestSafe('<!-- historical P0cSnapshotReceiver --> <application/>'),true);
});

test('replacement probe exists only in LabDebug and requires system DUMP permission',()=>{
 const variant=path.join(root,'android','app','src','labDebug');
 const manifest=path.join(variant,'AndroidManifest.xml');
 const xml=fs.readFileSync(manifest,'utf8');
 const receiver=xml.match(/<receiver\b[^>]*LabStructureSnapshotReceiver[^>]*>[\s\S]*?<\/receiver>/)?.[0];
 assert.ok(receiver);
 assert.match(receiver,/android:permission="android\.permission\.DUMP"/);
 assert.match(receiver,/android:exported="true"/);
 assert.equal((receiver.match(/<action\b/g)||[]).length,1);
 assert.match(receiver,/cn\.worktool\.open\.app\.lab\.action\.STRUCTURE_SNAPSHOT/);
 for(const f of trackedSources){if(f!==manifest)assert.ok(!fs.readFileSync(f,'utf8').includes('LabStructureSnapshotReceiver'),path.relative(root,f));}
 for(const f of appFiles.filter(f=>/\.(kt|java)$/.test(f))){
  if(!fs.readFileSync(f,'utf8').includes('class LabStructureSnapshotReceiver'))continue;
  assert.ok(f.startsWith(variant+path.sep),'receiver must not enter another variant');
 }
 assert.doesNotMatch(xml,/<uses-permission[^>]*DUMP/,'caller permission is not granted to the app');
});

test('read-only probe has no action, private text hash or arbitrary target channel',()=>{
 const dir=path.join(root,'android','app','src','labDebug','java','cn','worktool','open','app','lab');
 const source=fs.readFileSync(path.join(dir,'LabStructureSnapshotReceiver.kt'),'utf8');
 const capture=code(fs.readFileSync(path.join(dir,'LabStructureCapture.kt'),'utf8'));
 assert.match(code(source),/captureLabStructure\(AndroidWindowCaptureSource\(service\)/);
 const shared=code(fs.readFileSync(path.join(root,'android','app','src','main','java','cn','worktool','open','app','WindowCaptureContext.kt'),'utf8'));
 const surface=source+'\n'+capture+'\n'+shared;
 assert.doesNotMatch(surface,/performAction\s*\(|dispatchGesture\s*\(|ACTION_SET_TEXT|ACTION_CLICK|MessageDigest|sendReport\s*\(/);
 assert.equal((source.match(/intent\.getStringExtra\(/g)||[]).length,1);
 assert.match(source,/intent\.getStringExtra\("nonce"\)/);
 assert.doesNotMatch(surface,/interactiveRoots\s*\(/,'must not acquire roots from unrelated windows');
 assert.match(source,/android\.util\.AtomicFile/);
 assert.match(capture,/QueryWindowPolicy\.rejection/);
 assert.match(source,/armTimeout\(\)/);
});


test('owner metadata stays private to Lab and cannot approve the rejected window',()=>{
 const dir=path.join(root,'android','app','src','labDebug','java','cn','worktool','open','app','lab');
 const receiver=code(fs.readFileSync(path.join(dir,'LabStructureSnapshotReceiver.kt'),'utf8'));
 const model=code(fs.readFileSync(path.join(dir,'LabWindowOwnership.kt'),'utf8'));
 const capture=code(fs.readFileSync(path.join(dir,'LabStructureCapture.kt'),'utf8'));
 assert.match(capture,/if \(applicationCount != 1\) throw ambiguous\(windows, applicationCount, reads\)/);
 assert.match(receiver,/ambiguous=\{\s*windows, count, reads -> windowAmbiguity\(service,windows,count,reads\)/);
 assert.match(receiver,/return StructureProbeRejected\("APPLICATION_WINDOW_AMBIGUOUS",inventory,ownership\)/);
 assert.match(receiver,/code=="APPLICATION_WINDOW_AMBIGUOUS" && ownership!=null/);
 assert.match(receiver,/put\("acceptanceProof",false\)/);
 const refresh=receiver.slice(receiver.indexOf('override fun currentFacts()'),receiver.indexOf('override fun rootFacts()'));
 assert.match(refresh,/service\.windows/);assert.match(refresh,/matches\.singleOrNull\(\)/);
 assert.match(refresh,/WorkToolAccessibilityService\.instance === service/);
 const limit=capture.indexOf('if (windows.size > CAPTURE_WINDOW_LIMIT)');
 const metadata=capture.indexOf('val types = windows.map');
 assert.ok(limit>=0 && metadata>limit,'check the shared bound before reading window metadata');
 assert.doesNotMatch(model,/getChild|childCount|contentDescription|performAction|dispatchGesture|sendReport|https?:/);
 for(const f of appFiles.filter(f=>f.includes(`${path.sep}main${path.sep}`) && /\.(kt|java)$/.test(f))){
  const source=fs.readFileSync(f,'utf8');assert.doesNotMatch(source,/LabWindowOwnership|privatePackageName|OwnershipReport/,path.relative(root,f));
 }
});

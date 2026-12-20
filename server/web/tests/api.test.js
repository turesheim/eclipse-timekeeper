import {test} from 'node:test';
import assert from 'node:assert/strict';
import {Api} from '../src/api.js';
const reply = (body, owner = 'b3duZXItYQ', status = 200) => new Response(body === null ? null : JSON.stringify(body), {status, headers: {'X-Timekeeper-Owner': owner, ETag: '"opaque"'}});
test('pasted bearer tokens trim surrounding whitespace and reject malformed credentials before sending', async()=>{
  let requests=0;
  const fetcher=async(url,options)=>{requests++;assert.equal(options.headers.Authorization,'Bearer tkp_fixture-token');return reply({ownerId:'owner-a'});};
  await new Api(' \r\ntkp_fixture-token\t\n',fetcher).request('/me');assert.equal(requests,1);
  for(const token of ['tkp_fixture token','tkp_fixture\r\ntoken','tkp_'+ 'x'.repeat(4096)]) {
    await assert.rejects(new Api(token,fetcher).request('/me'),error=>error.code==='INVALID_TOKEN'&&!error.message.includes(token));
  }
  assert.equal(requests,1);
});
test('private binary downloads retain cookie/owner checks and reject late or foreign files', async()=>{
  const zip=(owner='b3duZXItYQ')=>new Response('synthetic archive',{headers:{'Content-Type':'application/zip','X-Timekeeper-Owner':owner}});
  const api=new Api(null,async(url,options)=>{assert.equal(options.headers.Accept,'application/zip');assert.equal(options.credentials,'same-origin');return zip();},{ownerId:'owner-a'});
  assert.equal(await (await api.request('/data/account/export',{binary:true})).data.text(),'synthetic archive');
  const foreign=new Api(null,async()=>zip('b3duZXItYg'),{ownerId:'owner-a'});await assert.rejects(foreign.request('/data/account/export',{binary:true}),error=>error.code==='OWNER_CHANGED');
  const invalid=new Api(null,async()=>reply({private:'must not be treated as ZIP'}));await assert.rejects(invalid.request('/data/account/export',{binary:true}),error=>error.code==='UNAVAILABLE');
  let finish;const late=new Api(null,()=>new Promise(resolve=>{finish=resolve;}));const pending=late.request('/data/account/export',{binary:true});late.close();finish(zip());await assert.rejects(pending,error=>error.code==='UNAUTHENTICATED');
  const denied=new Api(null,async()=>reply({code:'FORBIDDEN'},'b3duZXItYQ',403));await assert.rejects(denied.request('/data/account/export',{binary:true}),error=>error.code==='FORBIDDEN');
});
test('account ZIP downloads expose only the safe dated server filename',async()=>{
  for(const [disposition,expected] of [
    ['attachment; filename="timekeeper-account-2026-10-28.zip"','timekeeper-account-2026-10-28.zip'],
    ['attachment; filename="../private.zip"',undefined],
    ['attachment; filename="timekeeper-account.zip"',undefined],
    ['attachment; filename="timekeeper-account-2026-10-28.zip"; extra="untrusted"',undefined]
  ]) {
    const api=new Api(null,async()=>new Response('synthetic ZIP',{headers:{'Content-Type':'application/zip','Content-Disposition':disposition,'X-Timekeeper-Owner':'b3duZXItYQ'}}),{ownerId:'owner-a'});
    assert.equal((await api.request('/data/account/export',{binary:true})).fileName,expected);
  }
});
test('first empty page binds the session and rejects later owner changes', async () => {
  let index = 0;
  const api = new Api('never-display-token', async (url, options) => {
    assert.equal(options.redirect, 'error'); assert.equal(options.credentials, 'omit');
    if (index++ === 0) { assert.equal(options.headers['X-Timekeeper-Owner'], undefined); return reply({items: [], revision: 0, nextCursor: null}); }
    assert.equal(options.headers['X-Timekeeper-Owner'], 'b3duZXItYQ'); return reply({ownerId:'owner-b'}, 'b3duZXItYg');
  });
  await api.page('/projects'); assert.equal(api.owner, 'owner-a');
  await assert.rejects(api.request('/me'), error => error.code === 'OWNER_CHANGED'); assert.equal(api.owner, 'owner-a');
});
test('unsafe failures are reduced to stable messages and closed clients send nothing', async () => {
  const api = new Api('private-secret', async () => { throw new Error('private-secret foreign-body'); });
  await assert.rejects(api.request('/me'), error => error.code === 'UNAVAILABLE' && !error.message.includes('private-secret'));
  api.close(); await assert.rejects(api.request('/me'), error => error.code === 'UNAUTHENTICATED');
});
test('numeric versions never replace captured opaque conditional headers', async () => {
  const api = new Api('token', async (url, options) => { assert.equal(options.headers['If-Match'], '"captured-etag"'); assert.equal(options.headers['Idempotency-Key'], 'same-command'); return reply({ownerId:'owner-a', version:2}); });
  await api.request('/tasks/id', {method:'PUT', body:{summary:'draft'}, etag:'"captured-etag"', key:'same-command'});
});
test('invalid change progress triggers full resynchronization instead of a hot loop', async () => {
  const api = new Api('token', async () => reply({items:[], nextSequence:4, hasMore:true}));
  await assert.rejects(api.changes(4), error => error.code === 'RESYNC_REQUIRED');
});
test('pagination rejects repeated cursors and mixed-owner resources', async () => {
  const api = new Api('token', async () => reply({items:[], revision:1, nextCursor:'repeat'}));
  await assert.rejects(api.page('/tasks'), error => error.code === 'UNAVAILABLE');
  const foreign = new Api('token', async () => reply({items:[{ownerId:'owner-b'}], revision:1, nextCursor:null}));
  await assert.rejects(foreign.page('/tasks'), error => error.code === 'OWNER_CHANGED');
});
test('cookie requests use same-origin credentials and memory-only CSRF with stable owner binding', async () => {
  const api=new Api(null,async(url,options)=>{
    assert.equal(options.credentials,'same-origin');assert.equal(options.headers.Authorization,undefined);
    assert.equal(options.headers['X-Timekeeper-Owner'],'b3duZXItYQ');
    assert.equal(options.headers['X-CSRF-Token'],options.method==='GET' ? undefined:'csrf-fixture');return reply({ownerId:'owner-a'});
  },{ownerId:'owner-a',csrf:'csrf-fixture'});
  await api.request('/me');await api.request('/clients',{method:'POST',body:{name:'Private',color:'#123456'}});
});
test('a response arriving after logout cannot expose the previous account', async () => {
  let finish;const api=new Api(null,()=>new Promise(resolve=>{finish=resolve;}));
  const pending=api.request('/me');api.close();finish(reply({ownerId:'owner-a',private:'old draft'}));
  await assert.rejects(pending,error=>error.code==='UNAUTHENTICATED');
});
test('explicit bearer-to-cookie exchange accepts a Set-Cookie response without putting credentials in storage',async()=>{
  const api=new Api('existing-token',async(url,options)=>{assert.equal(url,'/api/v1/auth/token-login');assert.equal(options.credentials,'same-origin');assert.equal(options.headers.Authorization,'Bearer existing-token');return reply({ownerId:'owner-a',csrf:'csrf'});});
  await api.request('/auth/token-login',{method:'POST'});
});
test('an untouched UTC profile adopts local time conditionally and only once', async () => {
  let profile={ownerId:'owner-a',zoneId:'UTC',version:0},writes=0;
  const api=new Api('token',async(url,options)=>{
    assert.equal(url,'/api/v1/me');
    if(options.method==='PUT') {
      writes++;assert.equal(options.headers['If-Match'],'"opaque"');
      assert.deepEqual(JSON.parse(options.body),{zoneId:'Europe/Oslo'});
      profile={...profile,zoneId:'Europe/Oslo',version:1};
    }
    return reply(profile);
  });
  assert.equal((await api.initializeTimeZone('Europe/Oslo')).data.zoneId,'Europe/Oslo');
  assert.equal((await api.initializeTimeZone('America/Los_Angeles')).data.zoneId,'Europe/Oslo');
  assert.equal(writes,1);
});
test('explicit UTC and other configured zones are preserved on a different device', async () => {
  for(const profile of [{zoneId:'UTC',version:1},{zoneId:'Europe/Oslo',version:0}]) {
    const api=new Api('token',async(url,options)=>{assert.equal(options.method,'GET');return reply({ownerId:'owner-a',...profile});});
    assert.equal((await api.initializeTimeZone('America/Los_Angeles')).data.zoneId,profile.zoneId);
  }
});
test('a concurrent time zone choice wins over browser initialization', async () => {
  let reads=0,writes=0;
  const api=new Api('token',async(url,options)=>{
    if(options.method==='PUT') {writes++;return reply({code:'STALE_VERSION'},undefined,412);}
    return reply({ownerId:'owner-a',zoneId:reads++ ? 'Asia/Tokyo':'UTC',version:reads===1 ? 0:1});
  });
  assert.equal((await api.initializeTimeZone('Europe/Oslo')).data.zoneId,'Asia/Tokyo');assert.equal(writes,1);
});
test('read-only time zone initialization cannot prevent signing in', async () => {
  const api=new Api('token',async(url,options)=>options.method==='PUT' ? reply({code:'FORBIDDEN'},undefined,403):reply({ownerId:'owner-a',zoneId:'UTC',version:0}));
  assert.equal((await api.initializeTimeZone('Europe/Oslo')).data.zoneId,'UTC');
});
test('a lost time zone write reply is read back without repeating the write', async () => {
  let committed=false,writes=0;
  const api=new Api('token',async(url,options)=>{
    if(options.method==='PUT') {committed=true;writes++;throw new Error('connection lost');}
    return reply({ownerId:'owner-a',zoneId:committed ? 'Europe/Oslo':'UTC',version:committed ? 1:0});
  });
  assert.equal((await api.initializeTimeZone('Europe/Oslo')).data.zoneId,'Europe/Oslo');assert.equal(writes,1);
});

test('work-session Undo metadata is opt-in and validated after owner binding',async()=>{
  const id='5d905b2d-9783-4dc9-9b10-49c81f875c1f';
  const api=new Api('token',async(url,options)=>{
    assert.equal(options.headers['X-Timekeeper-Undo'],'true');const response=reply(null,undefined,204);
    response.headers.set('X-Timekeeper-Undo-Id',id);response.headers.set('X-Timekeeper-Undo-Seconds','600');return response;
  });
  assert.deepEqual((await api.request('/work-sessions/'+id,{method:'DELETE',undo:true})).undo,{id,seconds:600});
  const foreign=new Api('token',async()=>{const response=reply(null,'b3duZXItYg',204);response.headers.set('X-Timekeeper-Undo-Id',id);response.headers.set('X-Timekeeper-Undo-Seconds','600');return response;},{ownerId:'owner-a'});
  await assert.rejects(foreign.request('/work-sessions/'+id,{method:'DELETE',undo:true}),error=>error.code==='OWNER_CHANGED');
});

const snapshotDates=()=>({first:'2026-05-04',from:'2026-05-04T00:00:00Z',to:'2026-05-11T00:00:00Z'});
test('superseding a snapshot cancels every outstanding read without closing the account',async()=>{
  const controller=new AbortController(),signals=[];let stalled=true,started;
  const ready=new Promise(resolve=>started=resolve);
  const api=new Api('token',async(url,options)=>{
    if(stalled&&new URL(url,'http://localhost').pathname!=='/api/v1/me'){
      signals.push(options.signal);if(signals.length===10)started();
      await new Promise((resolve,reject)=>options.signal.addEventListener('abort',()=>reject(new Error('aborted')),{once:true}));
    }
    return snapshotReply(url);
  });
  const pending=api.snapshot(snapshotDates,null,{signal:controller.signal});
  const rejected=assert.rejects(pending,error=>error.code==='UNAVAILABLE');await ready;controller.abort();await rejected;
  assert.equal(signals.length,10);assert.ok(signals.every(signal=>signal.aborted));
  stalled=false;assert.equal((await api.snapshot(snapshotDates)).revision,1);
  await assert.rejects(api.snapshot(snapshotDates,null,{signal:controller.signal}),error=>error.code==='UNAVAILABLE');
});
function snapshotReply(url,reportRevision=1){
  const path=new URL(url,'http://localhost').pathname;
  if(path==='/api/v1/me')return reply({ownerId:'owner-a',zoneId:'UTC',version:1});
  if(path==='/api/v1/focus-areas')return reply({version:0,areas:[]});
  if(path.endsWith('/active'))return reply(null,undefined,204);
  if(path==='/api/v1/reports/activities')return reply({revision:reportRevision,total:'PT0S',days:[],generatedAt:'2026-05-04T12:00:00Z'});
  if(path.endsWith('/report'))return reply({revision:1,session:{id:'session-a'}});
  return reply({items:path==='/api/v1/work-sessions'?[{id:'session-a',start:'2026-05-04T08:00:00Z'}]:[],revision:1,nextCursor:null});
}
test('notes-only deltas retain the existing domain collections and verify report revisions',async()=>{
  const paths=[];let delta=false;
  const api=new Api('token',async url=>{
    if(!delta)return snapshotReply(url);
    const path=new URL(url,'http://localhost').pathname;paths.push(path);
    if(path==='/api/v1/changes')return reply({items:[{sequence:2,entityType:'PROFILE',workspaceImpact:'NOTES'}],nextSequence:2,hasMore:false});
    if(path.endsWith('/report'))return reply({revision:2,session:{id:'session-a'}});
    if(path==='/api/v1/reports/activities')return snapshotReply(url,2);
    throw new Error('Unexpected collection request');
  });
  const previous=await api.snapshot(snapshotDates);delta=true;
  const current=await api.refreshSnapshot(previous,snapshotDates);
  assert.equal(current.revision,2);assert.equal(current.tasks,previous.tasks);assert.equal(current.workSessions,previous.workSessions);
  assert.deepEqual(paths.sort(),['/api/v1/changes','/api/v1/reports/activities','/api/v1/work-sessions/session-a/report']);
});
test('note-source changes reload the task projection and revision races fall back to a full snapshot',async()=>{
  let delta=false,uncertain=false,foreign=false;
  const api=new Api('token',async url=>{
    if(!delta)return snapshotReply(url);
    const path=new URL(url,'http://localhost').pathname;
    if(path==='/api/v1/changes')return reply({items:[{sequence:2,entityType:'PROFILE',workspaceImpact:foreign?'UNKNOWN':'NOTE_SOURCES'}],nextSequence:2,hasMore:false});
    if(path==='/api/v1/tasks')return reply({items:[{id:'task-a',sourceNote:{title:'Updated source'}}],revision:uncertain?3:2,nextCursor:null});
    if(path.endsWith('/report'))return reply({revision:2,session:{id:'session-a'}});
    return snapshotReply(url,2);
  });
  const previous=await api.snapshot(snapshotDates);delta=true;
  const current=await api.refreshSnapshot(previous,snapshotDates);
  assert.equal(current.tasks[0].sourceNote.title,'Updated source');assert.equal(current.workSessions,previous.workSessions);
  uncertain=true;assert.equal(await api.refreshSnapshot(previous,snapshotDates),null);
  foreign=true;assert.equal(await api.refreshSnapshot(previous,snapshotDates),null);
});

test('exhausted cursor retries log only safe codes and request IDs',async t=>{
  const warning=t.mock.method(console,'warn',()=>{});
  const id='aaaaaaaa-bbbb-4ccc-8ddd-000000000001';
  let failures=0;
  const api=new Api('token',async url=>{
    if(url.startsWith('/api/v1/tasks?')){
      failures++;
      const response=reply({code:'CURSOR_EXPIRED',detail:'private diagnostic input'},undefined,409);
      response.headers.set('X-Timekeeper-Request-Id',failures===2?'invalid-private-header':id);
      return response;
    }
    return snapshotReply(url);
  });
  await assert.rejects(api.snapshot(snapshotDates),error=>error.code==='CURSOR_EXPIRED'&&error.message.includes('changing too quickly'));
  assert.equal(failures,3);
  assert.deepEqual(warning.mock.calls.map(call=>call.arguments),[
    ['Dagsverk workspace synchronization exhausted its retries',{conflicts:[
      {code:'CURSOR_EXPIRED',requestId:id},{code:'CURSOR_EXPIRED'},{code:'CURSOR_EXPIRED',requestId:id}
    ]}]
  ]);
});
test('snapshot reads overlap after owner binding and still confirm revisions and the selected session',async()=>{
  let release;const gate=new Promise(resolve=>{release=resolve;}),paths=new Set();let ready=false;
  const api=new Api('token',async(url,options)=>{
    const path=new URL(url,'http://localhost').pathname;
    if(!ready&&path!=='/api/v1/me'){
      assert.equal(options.headers['X-Timekeeper-Owner'],'b3duZXItYQ');paths.add(path);
      if(paths.size===10){ready=true;release();}
      await new Promise((resolve,reject)=>{gate.then(resolve);options.signal.addEventListener('abort',()=>reject(new Error('aborted')),{once:true});});
    }
    return snapshotReply(url);
  });
  const snapshot=await api.snapshot(snapshotDates,'session-a',{timeout:500});
  assert.equal(paths.size,10);assert.equal(snapshot.revision,1);assert.equal(snapshot.workSessionReport.session.id,'session-a');
});
test('snapshots retry a concurrent focus configuration change before publishing',async()=>{
  let reads=0;
  const api=new Api('token',async url=>new URL(url,'http://localhost').pathname==='/api/v1/focus-areas' ? reply({version:++reads===1?1:2,areas:[]}) : snapshotReply(url));
  const snapshot=await api.snapshot(snapshotDates);assert.equal(reads,4);assert.equal(snapshot.focusAreas.data.version,2);
});
test('parallel snapshots retry mixed revisions and never publish inconsistent data',async()=>{
  let profiles=0;
  const api=new Api('token',async url=>{if(new URL(url,'http://localhost').pathname==='/api/v1/me')profiles++;return snapshotReply(url,profiles<3?2:1);});
  const snapshot=await api.snapshot(snapshotDates);assert.equal(snapshot.report.revision,1);assert.equal(profiles,4);
});
test('report refresh reuses the account collections and rejects changed revisions',async()=>{
  const calls=[];let activityRevision=1,sessionRevision=1,sessionMissing=false;
  const api=new Api('token',async url=>{
    const route=new URL(url,'http://localhost');calls.push(route);
    if(route.pathname==='/api/v1/reports/activities')return reply({revision:activityRevision,total:'PT5S'});
    if(sessionMissing)return reply({code:'NOT_FOUND'},'b3duZXItYQ',404);
    return reply({revision:sessionRevision,session:{id:'session-a'},time:{duration:'PT5S'}});
  },{ownerId:'owner-a'});
  const snapshot={revision:1,clients:[],tasks:[],dates:{from:'2026-05-04T00:00:00Z',to:'2026-05-11T00:00:00Z'},
    profile:{data:{zoneId:'Europe/Oslo'}},workSessionReport:{session:{id:'session-a'}}};
  const next=await api.refreshReports(snapshot);
  assert.equal(next.clients,snapshot.clients);assert.equal(next.tasks,snapshot.tasks);
  assert.equal(next.report.total,'PT5S');assert.equal(next.workSessionReport.time.duration,'PT5S');
  assert.deepEqual(calls.map(route=>route.pathname),['/api/v1/reports/activities','/api/v1/work-sessions/session-a/report']);
  assert.equal(calls[0].searchParams.get('zoneId'),'Europe/Oslo');
  assert.equal(calls[0].searchParams.get('from'),snapshot.dates.from);
  activityRevision=2;assert.equal(await api.refreshReports(snapshot),null);
  activityRevision=1;sessionRevision=2;assert.equal(await api.refreshReports(snapshot),null);
  sessionMissing=true;assert.equal(await api.refreshReports(snapshot),null);
  calls.length=0;
  const withoutSession=await api.refreshReports({...snapshot,workSessionReport:null});
  assert.equal(withoutSession.workSessionReport,null);assert.equal(calls.length,1);
});
test('the snapshot deadline aborts outstanding reads together without signing out the session',async()=>{
  const signals=[];let stalled=true;
  const api=new Api('token',async(url,options)=>{
    if(stalled&&new URL(url,'http://localhost').pathname!=='/api/v1/me'){
      signals.push(options.signal);
      await new Promise((resolve,reject)=>options.signal.addEventListener('abort',()=>reject(new Error('aborted')),{once:true}));
    }
    return snapshotReply(url);
  });
  await assert.rejects(api.snapshot(snapshotDates,null,{timeout:30}),error=>error.code==='UNAVAILABLE');
  assert.equal(signals.length,10);assert.ok(signals.every(signal=>signal.aborted));stalled=false;
  assert.equal((await api.snapshot(snapshotDates)).revision,1);
});
test('binary upload bodies retain CSRF, owner binding and exact bytes',async()=>{
  const bytes=new Uint8Array([0,255,128,13,10]);let calls=0;
  const api=new Api(null,async(url,options)=>{
    calls++;assert.equal(url,'/api/v1/admin/instance/uploads/id/content?offset=0');
    assert.equal(options.headers['Content-Type'],'application/octet-stream');assert.equal(options.headers.Accept,'application/json');
    assert.equal(options.headers['X-CSRF-Token'],'csrf-fixture');assert.equal(options.headers['X-Timekeeper-Owner'],'b3duZXItYQ');
    assert.equal(options.credentials,'same-origin');assert.equal(options.redirect,'error');assert.equal(options.body,bytes);return reply({received:5});
  },{ownerId:'owner-a',csrf:'csrf-fixture'});
  assert.equal((await api.request('/admin/instance/uploads/id/content?offset=0',{method:'PUT',rawBody:bytes})).data.received,5);
  await assert.rejects(api.request('/anything',{method:'PUT',rawBody:bytes,body:{}}),TypeError);
  await assert.rejects(api.request('/anything',{method:'PUT',rawBody:'not binary'}),TypeError);assert.equal(calls,1);
  const foreign=new Api(null,async()=>reply({received:5},'b3duZXItYg'),{ownerId:'owner-a',csrf:'csrf-fixture'});
  await assert.rejects(foreign.request('/anything',{method:'PUT',rawBody:bytes}),error=>error.code==='OWNER_CHANGED');
});
test('an overlapping archive preparation gives a retryable message without treating the problem as ZIP bytes',async()=>{
  const api=new Api(null,async()=>reply({code:'ACCOUNT_ARCHIVE_BUSY'},'b3duZXItYQ',503),{ownerId:'owner-a'});
  await assert.rejects(api.request('/data/account/export',{binary:true}),error=>error.code==='ACCOUNT_ARCHIVE_BUSY'&&error.message==='The server is preparing another archive. Try again after it finishes.');
});

test('the verified startup profile supplies one snapshot, which still confirms its version',async()=>{
  const paths=[];
  const api=new Api('token',async(url,options)=>{
    assert.equal(options.headers['X-Timekeeper-Owner'],'b3duZXItYQ');
    const path=new URL(url,'http://localhost').pathname;paths.push(path);return snapshotReply(url);
  },{ownerId:'owner-a'});
  const profile={data:{ownerId:'owner-a',zoneId:'UTC',version:1},etag:'"startup"'};
  assert.equal(await api.initializeTimeZone('UTC',{profile,reuseForSnapshot:true}),profile);
  assert.deepEqual(paths,[]);
  assert.equal((await api.snapshot(snapshotDates)).profile.data.version,1);
  assert.equal(paths.filter(path=>path==='/api/v1/me').length,1);
  paths.length=0;await api.snapshot(snapshotDates);
  assert.equal(paths.filter(path=>path==='/api/v1/me').length,2);
});
test('a profile change during startup retries with current preferences and a foreign bootstrap is ignored',async()=>{
  let reads=0;const zones=[];
  const api=new Api('token',async url=>{
    if(new URL(url,'http://localhost').pathname==='/api/v1/me'){
      reads++;return reply({ownerId:'owner-a',zoneId:'Europe/Oslo',version:2});
    }
    return snapshotReply(url);
  },{ownerId:'owner-a'});
  const profile={data:{ownerId:'owner-a',zoneId:'UTC',version:1},etag:'"startup"'};
  await api.initializeTimeZone('UTC',{profile,reuseForSnapshot:true});
  const result=await api.snapshot(zone=>{zones.push(zone);return snapshotDates();});
  assert.deepEqual(zones,['UTC','Europe/Oslo']);assert.equal(reads,3);assert.equal(result.profile.data.version,2);
  const foreign={data:{ownerId:'owner-b',zoneId:'UTC',version:9},etag:'"foreign"'};
  assert.equal((await api.initializeTimeZone('UTC',{profile:foreign})).data.ownerId,'owner-a');assert.equal(reads,4);
});

test('workspace queries retain referenced ancestors and latest sessions while omitting unrelated account records',async()=>{
  const calls=[];
  const scope={sessions:{from:'2026-05-04T00:00:00Z',to:'2026-05-05T00:00:00Z'},planned:{plannedFrom:'2026-05-02',plannedTo:'2026-05-07'},allTasks:false};
  const api=new Api('token',async url=>{
    const route=new URL(url,'http://localhost');calls.push(route);
    const page=items=>reply({items,revision:1,nextCursor:null});
    if(route.pathname==='/api/v1/tasks'){
      if(route.searchParams.has('compact'))return page([{id:'catalog-task'}]);
      if(route.searchParams.has('plannedFrom'))return page([{id:'planned',parentTaskId:'parent'}]);
      const ids=route.searchParams.get('ids').split(',');
      return page(ids.map(id=>({id,...(id==='activity-task'?{parentTaskId:'parent'}:{})})));
    }
    if(route.pathname==='/api/v1/work-sessions')return page(route.searchParams.has('latestPerClient')?[{id:'latest',clientId:'client-a',start:'2026-05-05T08:00:00Z'}]:[{id:'visible',clientId:'client-a',start:'2026-05-04T08:00:00Z'}]);
    if(route.pathname==='/api/v1/activities')return page([{id:'activity',taskId:'activity-task'}]);
    if(route.pathname==='/api/v1/activities/active')return reply({id:'active',taskId:'active-task'});
    if(route.pathname.endsWith('/report'))return reply({revision:1,session:{id:'latest'}});
    if(route.pathname==='/api/v1/changes')return reply({items:[],nextSequence:1,hasMore:false});
    return snapshotReply(url);
  });
  const snapshot=await api.snapshot(snapshotDates,null,{scope:()=>scope});
  assert.deepEqual(snapshot.tasks.map(value=>value.id),['active-task','activity-task','parent','planned']);
  assert.deepEqual(snapshot.workSessions.map(value=>value.id),['latest','visible']);
  assert.ok(calls.filter(route=>route.pathname==='/api/v1/tasks').every(route=>route.searchParams.has('ids')||route.searchParams.has('plannedFrom')));
  calls.length=0;
  const updatedScope={...scope,sessions:{from:'2025-05-01T00:00:00Z',to:'2025-06-01T00:00:00Z'}};
  const changed=await api.refreshSnapshot(snapshot,snapshotDates,{scope:()=>updatedScope});
  assert.equal(changed.tasks,snapshot.tasks);
  assert.deepEqual(changed.scope,updatedScope);
  assert.deepEqual(calls.map(route=>route.pathname).sort(),['/api/v1/changes','/api/v1/work-sessions']);
  calls.length=0;
  const back=await api.refreshSnapshot(changed,snapshotDates,{scope:()=>scope});
  assert.deepEqual(back.workSessions,snapshot.workSessions);
  assert.deepEqual(calls.map(route=>route.pathname),['/api/v1/changes']);
  const taskScope={...scope,planned:null,allTasks:true};
  calls.length=0;
  const catalog=await api.refreshSnapshot(back,snapshotDates,{scope:()=>taskScope});
  assert.deepEqual(catalog.tasks,[{id:'catalog-task'}]);
  assert.deepEqual(calls.map(route=>route.pathname),['/api/v1/tasks']);
  const returned=await api.refreshSnapshot(catalog,snapshotDates,{scope:()=>scope});
  calls.length=0;
  const reopened=await api.refreshSnapshot(returned,snapshotDates,{scope:()=>taskScope});
  assert.equal(reopened.tasks,catalog.tasks);
  assert.deepEqual(calls.map(route=>route.pathname),['/api/v1/changes']);
});

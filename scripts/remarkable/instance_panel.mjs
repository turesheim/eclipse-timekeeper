// Only mounted by the disposable Desktop fixture. All credentials and storage belong to the private namespace.
import {readFileSync, writeFileSync} from 'node:fs';
import {createHash} from 'node:crypto';

const source = '/tmp/source.tkbackup';
const root = '/api/v1/admin/instance';

async function waitFor(read, key, value) {
  const end = Date.now() + 90000;
  while (Date.now() < end) {
    const result = await read();
    if (result[key] === value) return result;
    if (['FAILED','EXPIRED','REJECTED'].includes(result[key])) break;
    await new Promise(resolve=>setTimeout(resolve,300));
  }
  throw new Error();
}

export async function instance(context,origin,data,stage) {
  if (origin !== 'https://127.0.0.1:8443') throw new Error();
  const headers = {Origin:origin};
  async function call(method,path,body) {
    const response = await context.request.fetch(path,{method,headers,data:body,timeout:60000});
    if (!response.ok()) throw new Error('HTTP ' + response.status());
    if (response.headers()['x-timekeeper-owner']) headers['X-Timekeeper-Owner'] = response.headers()['x-timekeeper-owner'];
    if (response.headers()['content-type']?.startsWith('application/json')) {
      const result = await response.json();
      if (result.csrf) headers['X-CSRF-Token'] = result.csrf;
      return result;
    }
    return response.body();
  }
  stage('instance administrator session');
  const status = await call('GET','/api/v1/auth/status');
  if (data.instance === 'backup') {
    if (status.setupRequired) throw new Error();
    await call('POST','/api/v1/auth/login',{username:'fixture-admin',password:data.password,remember:false});
    stage('create encrypted instance backup');
    const job = await call('POST',root + '/backups',{currentPassword:data.password,passphrase:data.passphrase});
    const path = root + '/operations/' + job.id;
    await waitFor(()=>call('GET',path),'state','READY');
    stage('download encrypted instance backup');
    await call('POST',path + '/download-grant',{currentPassword:data.password});
    const archive = await call('GET',path + '/content');
    writeFileSync(source,archive,{flag:'wx',mode:0o600});
    console.log('PASS encrypted backup from the password-authenticated synthetic administrator');
    return;
  }
  // The destination has its own empty database, one fresh setup code and no token registry.
  if (data.instance !== 'restore' || !status.setupRequired || !data.setup) throw new Error();
  await call('POST','/api/v1/auth/setup',{code:data.setup,username:'destination-admin',displayName:'New instance',
    email:'destination@example.invalid',password:data.password});
  stage('upload instance backup to fresh database');
  const archive = readFileSync(source);
  const upload = await call('POST',root + '/uploads',{currentPassword:data.password,bytes:archive.length,
    sha256:createHash('sha256').update(archive).digest('hex')});
  const path = root + '/uploads/' + upload.operation.id;
  const chunk = 1024 * 1024;
  for (let i=0; i<archive.length; i+=chunk) {
    await call('PUT',path + '/content?offset=' + i,archive.subarray(i,i + chunk));
  }
  const proof = {currentPassword:data.password,passphrase:data.passphrase};
  stage('validate instance backup');
  await call('POST',path + '/validate',proof);
  await waitFor(async()=> (await call('GET',path)).operation,'state','REVIEW');
  stage('stage instance recovery');
  const review = await call('GET',path + '/staging');
  await call('POST',path + '/staging',{...proof,operationVersion:review.operationVersion,
    publicOrigin:origin,passkeyRpId:'AUTO',passkeysEnabled:false});
  const ready = await waitFor(()=>call('GET',path + '/staging'),'phase','READY');
  stage('confirm recovery of disposable target');
  if (ready.target.packageId !== 'dagsverk') throw new Error();
  const confirmed = await call('POST',path + '/confirm',{currentPassword:data.password,
    operationVersion:ready.operationVersion,generation:ready.generation,confirmation:'RESTORE dagsverk'});
  if (confirmed.phase !== 'PENDING_RESTART') throw new Error();
  const blocked = await context.request.get('/api/v1/clients',{headers});
  if (blocked.status() !== 503) throw new Error('HTTP ' + blocked.status());
  console.log('PASS separate empty target accepted the encrypted backup and fenced ordinary requests until restart');
}

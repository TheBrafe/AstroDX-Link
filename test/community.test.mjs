import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { createHash, randomBytes } from 'node:crypto';
import { mkdirSync, mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { Library, parseMaidata, chartContentHash } from '../server/lib/library.mjs';
import { createServer } from 'node:net';

test('upload, search, second account download, rank isolation',async t=>{
  const root=mkdtempSync(join(tmpdir(),'adx-community-'));
  const charts=join(root,'charts'), single=join(charts,'rated');
  mkdirSync(single,{recursive:true});
  const official='&title=Same\n&artist=Artist\n&lv_5=14\n&inote_5=(120){4}1,2,3,4,E';
  const custom=official.replace('1,2','2,1');
  const audio=Buffer.from('ID3-test-fixture-12345');
  writeFileSync(join(single,'maidata.txt'),official);
  writeFileSync(join(single,'track.mp3'),audio);
  const lib=new Library(charts);lib.scan();
  const id=lib.list()[0].id;
  writeFileSync(join(root,'rating-charts.json'),JSON.stringify({[id]:{master:14}}));
  const probe=createServer().listen(0,'127.0.0.1');
  await once(probe,'listening');
  const port=probe.address().port;
  await new Promise(r=>probe.close(r));
  const child=spawn(process.execPath,[fileURLToPath(new URL('../server/index.mjs',import.meta.url)),
    '--port',String(port),'--host','127.0.0.1','--data',root,'--charts',charts],{stdio:['ignore','pipe','inherit']});
  t.after(async()=>{
    if(child.exitCode===null){const exit=once(child,'exit');child.kill();await exit;}
    rmSync(root,{recursive:true,force:true,maxRetries:3});
  });
  const base='http://127.0.0.1:'+port+'/api/';
  for(let i=0;i<80;i++){
    try{if((await fetch(base+'community')).ok)break;}catch{}
    await new Promise(r=>setTimeout(r,50));
  }
  function request(path,token,body){
    return fetch(base+path,{method:body?'POST':'GET',headers:{'x-adx-secure':'on',authorization:'Bearer '+token},
      body:Buffer.isBuffer(body)?body:JSON.stringify(body)});
  }
  const account=async handle=>(await (await request('social/register','',{handle,password:randomBytes(16).toString('hex'),name:handle})).json()).token;
  const author=await account('test_author'), player=await account('test_player');
  assert.ok(author&&player);
  function pack(text){
    const header=Buffer.alloc(14);
    header.write('ADX1');header[4]=1;
    header.writeUInt32BE(Buffer.byteLength(text),6);header.writeUInt32BE(audio.length,10);
    return Buffer.concat([header,Buffer.from(text),audio]);
  }
  const body=pack(custom);
  // Same fixture is produced on Android in ImportTest.
  assert.equal(createHash('sha256').update(body).digest('hex'),'f0669c0fc38fd07f9ea57618474a77502c47ba0fccc1a2341147af3e4c11222d');
  assert.equal((await request('community','',body)).status,401);
  assert.equal((await request('community',author,pack(official))).status,409);
  assert.equal((await request('community',author,body.subarray(0,20))).status,400);
  assert.equal((await request('community',author,body)).status,201);
  assert.equal((await request('community',author,body)).status,409);
  const {charts:rows}=await (await request('community?q=author',player)).json();
  assert.equal(rows.length,1);assert.equal(rows[0].uploader,'test_author');
  assert.equal(rows[0].id,chartContentHash(custom));
  const file=await request('community/'+rows[0].id,player);
  assert.deepEqual(Buffer.from(await file.arrayBuffer()),body);
  assert.equal(rows[0].sha256,createHash('sha256').update(body).digest('hex'));
  assert.equal((await (await request('charts',player)).json()).charts.length,1);
  const score={title:'Same',artist:'Artist',level:'14',difficulty:'master',achievement:100,dxScore:200};
  const submit=async records=>(await request('social/import-scores',player,{records})).json();
  const blocked=await submit([score,{...score,contentHash:rows[0].id},{...score,community:true,contentHash:chartContentHash(official)}]);
  assert.equal(blocked.matched,0);assert.equal(blocked.rating,0);
  const normal=await submit([{...score,contentHash:chartContentHash(official)}]);
  assert.equal(normal.matched,1);assert.ok(normal.rating>0);
  assert.equal((await submit([{...score,achievement:101,contentHash:rows[0].id}])).rating,normal.rating);
  const variant = official.replace('Same','完全不同的名称').replace('(120)','(120.0)').replace('2,3','2, || comment\r\n3');
  const noteHash = parseMaidata(variant).noteHashes.master;
  assert.equal(noteHash,'0338fa9e82d4de61a23ee981465f3587da2307fcee68542036c2e8d7000e9340');
  const imported = {difficulty:'master',achievement:100,dxScore:200,contentHash:chartContentHash(variant),noteHash};
  const alias = await submit([{...imported,title:'Different',constant:15,rating:99999}]);
  assert.equal(alias.matchedByNotes,1);
  assert.equal(alias.rating,normal.rating);
  const retry = await submit(Array(266).fill(imported));
  assert.equal(retry.matchedByNotes,266);
  assert.equal(retry.bestCount,1);
  assert.equal(retry.updated,0);
  assert.equal(retry.rating,normal.rating);
  const rejected = await submit([{...imported,contentHash:rows[0].id},{...imported,contentHash:chartContentHash(official),noteHash:parseMaidata(custom).noteHashes.master},
    {...imported,difficulty:'expert'},{...imported,title:'Same',noteHash:parseMaidata(custom).noteHashes.master},
    {...imported,community:true},{...imported,contentHash:undefined}]);
  assert.equal(rejected.matched,0);
  assert.equal(rejected.unknownChart,3);
  assert.equal(parseMaidata('&lv_1=3\n&inote_6=(120){4}1,2,3,4,E').noteHashes.remaster,noteHash);
  const history=await (await request('social/history',player,{})).json();
  assert.equal(history.rating.charts.length,1);assert.equal(history.rating.charts[0].chart_id,id);
});

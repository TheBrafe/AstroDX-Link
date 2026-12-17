import { test } from 'node:test';
import assert from 'node:assert/strict';
import { targets, lookup, collect, resolveRatings, applyRatings } from '../server/lib/auto-ratings.mjs';

const chart = { id:'song',prefix:'00 test/010888 TEST',title:'ＴＥＳＴ [DX]',artist:'Artist',contentHash:'new',
  playable:true,difficulties:[{name:'master',level:'14+',hasNotes:true},{name:'expert',level:'12.0',hasNotes:true}] };
const lib = { get:()=>chart, pack:{ratings:{song:{expert:12}}} };
const queries=targets(lib,{});
const fish={ id:'10888',type:'DX',title:'Test',basic_info:{artist:'Artist'},ds:[3,6,12,14.8],level:['3','6','12','14+'] };
const lxns={songs:[{id:888,title:'Test',artist:'artist',difficulties:{dx:[{type:'dx',difficulty:3,level:'14+',level_value:14.8}]}}]};

test('correct SD/DX identity, difficulty, level and unique source required',()=>{
  assert.equal(queries.length,1);
  assert.deepEqual(lookup('fish',[fish],queries),[14.8]);
  assert.deepEqual(lookup('lxns',lxns,queries),[14.8]);
  for(const change of [{id:'888'},{type:'SD'},{basic_info:{artist:'someone else'}},{ds:[0,0,0,16]},{level:['3','6','12','14']}])
    assert.deepEqual(lookup('fish',[{...fish,...change}],queries),[null]);
  assert.deepEqual(lookup('fish',[fish,fish],queries),[null]);
  assert.deepEqual(lookup('jp',{songs:[{title:'Test',artist:'artist',sheets:[{type:'dx',difficulty:'master',level:'14+',internalLevel:null,internalLevelValue:14.7}]}]},queries),[null]);
  assert.deepEqual(resolveRatings(queries,{fish:[14.7],lxns:[14.8]}),[]);
});

test('offline fallback never overwrites known values or applies to changed, custom or Utage files',async()=>{
  const {rows,failed}=await collect(queries,async (url,key)=>{
    if(key==='lxns') return lxns;
    throw Error('offline');
  });
  assert(failed.includes('fish'));
  assert.equal(rows.length,1);
  assert.equal(applyRatings(lib,{},[{...rows[0],hash:'old'}]),0);
  const metadata={song:{master:14.6}};
  assert.equal(applyRatings(lib,metadata,rows),0);
  assert.equal(metadata.song.master,14.6);
  for(const flag of ['community','utage']) assert.equal(applyRatings({...lib,get:()=>({...chart,[flag]:true})},{},rows),0);
  const blank={};
  assert.equal(applyRatings(lib,blank,rows),1);
  assert.equal(blank.song.master,14.8);
});

import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdir, mkdtemp, realpath, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { setTimeout as wait } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { danById, DAN_SONGS } from '../server/lib/dan.mjs';
import { Room } from '../server/lib/room.mjs';

const judgements = { great: 0, good: 0, miss: 20 };

async function testServer(t) {
  const directory = await mkdtemp(join(tmpdir(), 'adxlink-sequential-dan-'));
  const charts = join(directory, 'charts');
  let child;
  let exited;
  t.after(async () => {
    if (child) {
      child.kill();
      await exited.catch(() => {});
    }
    const resolved = await realpath(directory);
    assert.equal(dirname(resolved), await realpath(tmpdir()));
    await rm(resolved, { recursive: true });
  });
  await mkdir(charts);
  for (let index = 0; index < DAN_SONGS; index++) {
    const folder = join(charts, `song-${index}`);
    await mkdir(folder);
    await writeFile(join(folder, 'maidata.txt'), `&title=Test song ${index}\n&lv_5=14.5\n&inote_5=(120){4}1,\n`);
    await writeFile(join(folder, 'track.mp3'), Buffer.alloc(1024));
  }

  const socket = createServer().listen(0, '127.0.0.1');
  await once(socket, 'listening');
  const { port } = socket.address();
  await new Promise((resolve, reject) => socket.close(error => error ? reject(error) : resolve()));
  child = spawn(process.execPath, [fileURLToPath(new URL('../server/index.mjs', import.meta.url)),
    '--port', String(port), '--host', '127.0.0.1', '--charts', charts, '--data', join(directory, 'data')],
  { stdio: ['ignore', 'ignore', 'pipe'] });
  exited = once(child, 'close');
  let errors = '';
  child.stderr.setEncoding('utf8').on('data', chunk => { errors += chunk; });
  const request = async (path, body, status = 200, token = '') => {
    const response = await fetch(`http://127.0.0.1:${port}/api/${path}`, {
      signal: AbortSignal.timeout(3000),
      ...(body === undefined ? {} : { method: 'POST', headers: { 'Content-Type': 'application/json', 'x-adx-secure': 'on', ...(token ? { authorization: 'Bearer ' + token } : {}) },
        body: JSON.stringify(body) }),
    });
    const data = await response.json();
    assert.equal(response.status, status, JSON.stringify(data));
    return data;
  };
  for (let attempt = 0; attempt < 100; attempt++) {
    const ready = await request('health').catch(() => false);
    if (ready) return request;
    assert.equal(child.exitCode, null, errors);
    await wait(50);
  }
  assert.fail(`Test server never became ready: ${errors}`);
}

test('MASTER 超上级 reveals and configures one song at a time through the HTTP API', async (t) => {
  const request = await testServer(t);
  const { state: { code }, token } = await request('room/create', { dan: 'super', supportsMirror: true });
  const act = (action, body, status) => request(`room/${action}`, { code, token, ...body }, status);
  let { state } = await act('ready', { ready: true });
  const revealed = [];
  for (let index = 0; index < DAN_SONGS; index++) {
    assert.equal(state.phase, 'mirrors');
    assert.equal(state.mirrorRoundIndex, index);
    assert.equal(state.totalRounds, DAN_SONGS);
    assert.equal(state.round, null);
    assert.equal(state.you.mirrorsConfirmed, false);
    assert.equal(state.playlist.length, 1);
    assert.deepEqual(state.history.map(song => song.title), revealed);
    const [song] = state.playlist;
    assert.equal(song.index, index);
    assert.equal(song.mirror, 0);
    assert.ok(!revealed.includes(song.title));
    revealed.push(song.title);
    await act('next', {}, 409);
    await act('mirror', { index: index + 1, mirror: 2 }, 409);
    if (index > 0) await act('mirror', { index: index - 1, confirm: true }, 409);

    const mirror = (index + 1) % 4;
    if (mirror !== 0) await act('mirror', { index, mirror });
    const confirm = index === 1 ? { confirm: true } : { index, confirm: true };
    const { state: preparing } = await act('mirror', confirm);
    assert.equal(preparing.phase, 'preparing');
    assert.equal(preparing.round.title, song.title);
    assert.equal(preparing.round.mirror, mirror);
    const { state: { round } } = await act('armed');
    await wait(Math.max(0, round.startAt - Date.now()) + 30);
    ({ state } = await act('round-result', {
      roundIndex: index, startAt: round.startAt, achievement: 0, dxScore: 0, ...judgements,
    }));
    assert.equal(state.phase, 'settled');
    assert.equal(state.dan.played, index + 1);
    assert.equal(state.dan.failed, true);
    assert.deepEqual(state.playlist.map(item => item.title), revealed);
    const { matches } = await request('matches');
    assert.deepEqual(matches.find(item => item.room === code && item.round === index)?.charts, revealed);
    ({ state } = await act('next'));
  }
  assert.equal(state.phase, 'done');
  assert.equal(state.round, null);
  assert.equal(state.history.length, DAN_SONGS);
});

function createDan(tier, supportsMirror) {
  const dan = danById(tier);
  const randomPool = () => Array.from({ length: DAN_SONGS }, (_, index) => [{ chartId: String(index) }]);
  const room = new Room('段位', { dan, randomFilter: dan, randomPool });
  const { seat } = room.addSeat('玩家');
  seat.supportsMirror = supportsMirror;
  room.setReady(seat, true);
  return { room, seat };
}

function settleAndContinue(room, seat) {
  assert.ok(room.arm(seat, true).ok);
  assert.ok(room.submit(seat, { judgements }).ok);
  assert.ok(room.ack(seat).ok);
}

test('MASTER 超上级 skips the mirror phase for older clients and expires the current round', () => {
  const { room, seat } = createDan('super', false);
  assert.equal(room.phase, 'preparing');
  assert.equal(room.serialize(seat).playlist.length, 1);
  seat.supportsMirror = true;
  settleAndContinue(room, seat);
  assert.equal(room.phase, 'mirrors');
  assert.ok(room.setMirror(seat, { index: 1, mirror: 2 }).ok);
  room.expireMirrors(room.mirrorEndsAt - 1);
  assert.equal(room.phase, 'mirrors');
  room.expireMirrors(room.mirrorEndsAt);
  assert.equal(room.phase, 'preparing');
  const { index, mirror } = room.serialize(seat).round;
  assert.deepEqual({ index, mirror }, { index: 1, mirror: 2 });
});

test('MASTER 上级逐首揭晓并保留四曲个人成绩', () => {
  const {room,seat} = createDan('advanced',true);
  for(let i=0;i<DAN_SONGS;i++){
    const state=room.serialize(seat);
    assert.equal(state.phase,'mirrors');
    assert.deepEqual(state.playlist.map(p=>p.index),[i]);
    room.expireMirrors(room.mirrorEndsAt);
    room.arm(seat,true);
    assert.ok(room.submit(seat,{judgements,achievement:98.125+i,dxScore:1200+i}).ok);
    const row=room.serialize(seat).history[i];
    assert.equal(row.entries[0].achievement,98.125+i);
    assert.equal(row.entries[0].dxScore,1200+i);
    room.ack(seat);
  }
  assert.equal(room.serialize(seat).phase,'done');
  assert.equal(room.serialize(seat).history.length,4);
});

test('好友共用同一份超上级歌单，各自结算生命值', async t => {
  const post = await testServer(t);
  const register = async handle => (await post('social/register', {handle, password:crypto.randomUUID()})).token;
  const host = await register('test_host'), guest = await register('test_guest');
  await post('social/friend/request', {target:'test_guest'}, 200, host);
  await post('social/friend/reply', {target:'test_host', accept:true}, 200, guest);
  await post('social/status', {}, 200, guest);
  const {token, state:{code}} = await post('room/create', {dan:'super', supportsMirror:true}, 200, host);
  const first = (await post('room/ready', {code,token,ready:true})).state.playlist[0];
  await post('room/dan-invite', {code,token}, 403, guest);
  await post('room/dan-invite', {code,token}, 200, host);
  await post('social/invite', {code,roomToken:token,target:'test_guest'}, 200, host);
  const joined = await post('social/invite/reply', {code,accept:true}, 200, guest);
  const peer = joined.token;
  await post('room/state?code='+code+'&token='+peer+'&mirror=1');
  await post('room/ready', {code,token:peer,ready:true});
  const prepared = (await post('room/ready', {code,token,ready:true})).state;
  assert.equal(prepared.playlist.length,1);
  assert.equal(prepared.playlist[0].chartId,first.chartId);
  for (const key of [peer,token]) await post('room/mirror',{code,token:key,index:0,confirm:true});
  await post('room/armed',{code,token:peer});
  const {state:{round}} = await post('room/armed',{code,token});
  await wait(Math.max(0,round.startAt-Date.now())+30);
  for (const key of [peer,token]) await post('room/round-result',{code,token:key,roundIndex:0,startAt:round.startAt,
    achievement:0,dxScore:0,great:0,good:0,miss:key===peer ? 20 : 0});
  for (const key of [peer,token]) {
    const {state} = await post('room/state?code='+code+'&token='+key);
    for (const value of [state.dan,state.round.result.dan,state.history[0].dan])
      assert.equal(value.remaining,key===peer ? 0 : 100);
  }
});

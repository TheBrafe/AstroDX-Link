#!/usr/bin/env node
/**
 * AstroDX 联机服务端
 *
 *   node server/index.mjs --port 8787 --charts ./charts
 *
 * 核心流程：
 *   1. 房间：建房 / 加入 / 准备
 *   2. 双方选谱后把同一份谱面下发给两人
 *   3. 双方打完上报成绩 → 服务端算分、出胜负
 * 不参与、不修改任何游戏内判定。
 *
 * 零依赖：只用 node 内置模块。
 */
import { createServer } from 'node:http';
import { existsSync, mkdirSync, readFileSync, writeFileSync, statSync } from 'node:fs';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { decodeCache, findRecord } from './lib/cache.mjs';
import { Community } from './lib/community.mjs';
import { Library } from './lib/library.mjs';
import { RoomManager } from './lib/room.mjs';
import { MacroStore } from './lib/macro.mjs';
import { Social, SocialError } from './lib/social.mjs';
import { startRatings } from './lib/auto-ratings.mjs';
import { randomFilter, randomPool } from './lib/random-songs.mjs';
import { DAN_SONGS, danById, danJudgements } from './lib/dan.mjs';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const args = parseArgs(process.argv.slice(2));
const PORT = Number(args.port || process.env.PORT || 8787);
const HOST = args.host || '127.0.0.1';
const CHARTS_DIR = resolve(args.charts || join(ROOT, 'charts'));
const DATA_DIR = resolve(args.data || join(ROOT, 'data'));
const ADMIN_TOKEN = args['admin-token'] || process.env.ADX_ADMIN_TOKEN || '';
const MAX_BODY = 12 * 1024 * 1024;

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (!arg.startsWith('--')) continue;
    const key = arg.slice(2);
    const next = argv[i + 1];
    if (next === undefined || next.startsWith('--')) out[key] = true;
    else { out[key] = next; i++; }
  }
  return out;
}

const library = new Library(CHARTS_DIR, { includeVideo: Boolean(args['with-video']) });
const rooms = new RoomManager();
const matchesFile = join(DATA_DIR, 'matches.json');
// 准备阶段最长等多久（两边各自拉起游戏、进曲库、选中这一首）
const ARM_TIMEOUT_MS = Number(args['arm-timeout'] || 75000);
const macro = new MacroStore(DATA_DIR);

mkdirSync(DATA_DIR, { recursive: true });
const social = new Social(DATA_DIR, rooms);
const chartCount = library.scan();
social.configurePack(library);
startRatings(library, social, DATA_DIR);
const community = new Community(DATA_DIR, social.db, library);
console.log(`[adxlink] 曲库 ${CHARTS_DIR} → ${chartCount} 个谱面包`);

// 5 秒扫一次：掉线/准备超时/对局卡死都要尽快关房，不能等玩家自己发现
setInterval(() => rooms.sweep(), 5000).unref();

// ------------------------------------------------------------------ http

const server = createServer(async (req, res) => {
  const started = Date.now();
  const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
  const path = url.pathname;

  try {
    if (req.method === 'OPTIONS') return send(res, 204, null);

    const secure = req.headers['x-adx-secure'] === 'on';
    const accountToken = secure ? (req.headers.authorization || '').replace(/^Bearer /, '') : '';
    const account = social.user(accountToken);
    if (path === '/api/community' && req.method === 'GET') return json(res, 200, community.list(url.searchParams));
    if (path === '/api/community' && req.method === 'POST') {
      if (!secure || !account) return fail(res, 401, '请先登录联机账号');
      return json(res, 201, await community.upload(req, account));
    }
    const shared = path.match(/^\/api\/community\/([0-9a-f]{64})$/);
    if (shared && req.method === 'GET') return community.download(shared[1], res);
    if (path.startsWith('/api/social/') && req.method === 'POST' && secure) {
      const body = (await readJson(req)) || {};
      if (path === '/api/social/register' || path === '/api/social/login') {
        return json(res, 200, await social.authenticate(body, path.endsWith('/register')));
      }
      if (!account) return fail(res, 401, '请重新登录');
      const room = rooms.get(body.code);
      const seat = room?.seatOf(body.roomToken);
      switch (path) {
        case '/api/social/logout': return json(res, 200, social.logout(accountToken, account));
        case '/api/social/status': return json(res, 200, social.snapshot(account));
        case '/api/social/friend/request': return json(res, 200, social.request(account, body.target));
        case '/api/social/friend/reply': return json(res, 200, social.reply(account, body.target, body.accept === true));
        case '/api/social/invite': return json(res, 200, social.invite(account, body.target, room, seat));
        case '/api/social/invite/reply': return json(res, 200, social.answerInvite(account, String(body.code || ''), body.accept === true));
        case '/api/social/history': return json(res, 200, social.history(account, body));
        case '/api/social/import-scores': return json(res, 200, social.importScores(account, body.records));
        default: return fail(res, 404, 'not_found');
      }
    }

    if (path === '/' || path === '/index.html') {
      return sendFile(res, join(ROOT, 'server', 'public', 'index.html'), 'text/html; charset=utf-8');
    }
    if (path === '/api/health') {
      return json(res, 200, {
        ok: true,
        name: 'adxlink',
        version: 1,
        charts: library.charts.size,
        rooms: rooms.rooms.size,
        uptime: Math.round(process.uptime()),
        serverTime: Date.now(),
        preroll: ARM_TIMEOUT_MS,
      });
    }
    if (path === '/api/charts') {
      return json(res, 200, { charts: library.list() });
    }

    let match = path.match(/^\/api\/chart\/([a-z0-9]+)$/i);
    if (match) {
      const chart = library.get(match[1]);
      if (!chart) return fail(res, 404, 'chart_not_found');
      return json(res, 200, {
        id: chart.id,
        title: chart.title,
        artist: chart.artist,
        difficulties: chart.difficulties,
        folder: chart.folder,
      });
    }

    match = path.match(/^\/api\/chart\/([a-z0-9]+)\/package$/i);
    if (match) {
      const id = match[1];
      const buffer = library.packageOf(id);
      if (!buffer) return fail(res, 404, 'chart_not_found');
      res.writeHead(200, {
        'Content-Type': 'application/zip',
        'Content-Length': buffer.length,
        'Content-Disposition': `attachment; filename="${id}.adx.zip"`,
        'Cache-Control': 'no-store',
      });
      return res.end(buffer);
    }

    // 曲绘（选歌界面用）：一首一张，客户端按需拉，带缓存
    match = path.match(/^\/api\/chart\/([a-z0-9]+)\/cover$/i);
    if (match) {
      const cover = library.coverOf(match[1]);
      if (!cover) return fail(res, 404, 'cover_not_found');
      const isPng = cover.length > 8 && cover[0] === 0x89 && cover[1] === 0x50;
      res.writeHead(200, {
        'Content-Type': isPng ? 'image/png' : 'image/jpeg',
        'Content-Length': cover.length,
        'Cache-Control': 'public, max-age=86400',
        'Access-Control-Allow-Origin': '*',
      });
      return res.end(cover);
    }

    if (path === '/api/room/create' && req.method === 'POST') {
      if (accountToken && !account) return fail(res, 401, '请重新登录');
      const body = await readJson(req);
      const name = account?.name || (body.name || '房主').toString().slice(0, 16);
      const solo = body.solo === true;
      const maxSeats = solo ? 1 : Math.min(4, Math.max(2, Math.floor(Number(body.maxSeats) || 2)));
      const dan = typeof body.dan === 'string' ? danById(body.dan) : null;
      if (body.dan != null && !dan) return fail(res, 400, '未知的随机段位');
      if (solo && (dan || body.randomFilter != null)) return fail(res, 400, '单人测试使用手动选歌');
      const filter = dan ?? (body.randomFilter == null ? null : randomFilter(body.randomFilter));
      const poolFor = (selection) => randomPool(library.charts.values(), social.metadata, selection);
      if (body.randomFilter != null && !filter) return fail(res, 400, '难度定数请输入 1.0–15.0，最低定数不能高于最高定数');
      if (filter) {
        const available = poolFor(filter).length;
        const required = dan ? DAN_SONGS : maxSeats;
        if (available < required) return fail(res, 409, `符合条件的歌曲只有 ${available} 首，需要 ${required} 首`
          + (dan ? '' : '，请放宽难度或减少人数'));
      }
      const { room, seat } = rooms.create(name, {
        maxSeats,
        solo,
        dan,
        randomFilter: filter,
        randomPool: poolFor,
        picksPerPlayer: Number(body.picksPerPlayer) || 1,
        pickMode: body.pickMode === 'block' ? 'block' : 'turn',
        shufflePlay: Boolean(body.shufflePlay),
        // 0 = 按人数自动算（2 人 75s、4 人 105s）；显式传了 --arm-timeout 才以参数为准
        armTimeoutMs: Number(args['arm-timeout']) || 0,
      }, account?.handle);
      seat.supportsMirror = body.supportsMirror === true;
      if (solo) room.setReady(seat, true);
      console.log(`[room ${room.code}] 创建，房主 ${name}，模式 ${room.maxSeats} 人 × ${room.picksPerPlayer} 首（${room.pickMode === 'block' ? '连选' : '轮流'}）`);
      return json(res, 200, { token: seat.token, state: room.serialize(seat) });
    }

    if (path === '/api/room/join' && req.method === 'POST') {
      if (accountToken && !account) return fail(res, 401, '请重新登录');
      const body = await readJson(req);
      const room = rooms.get(body.code);
      if (!room) return fail(res, 404, 'room_not_found');
      const result = room.addSeat(account?.name || (body.name || '玩家').toString(), account?.handle);
      if (result.error) return fail(res, 409, result.error);
      result.seat.supportsMirror = body.supportsMirror === true;
      console.log(`[room ${room.code}] ${result.seat.name} 加入（${room.seats.length} 人）`);
      return json(res, 200, { token: result.seat.token, state: room.serialize(result.seat) });
    }

    if (path === '/api/room/state' && req.method === 'GET') {
      const room = rooms.get(url.searchParams.get('code'));
      if (!room) return fail(res, 404, 'room_not_found');
      const seat = room.seatOf(url.searchParams.get('token'));
      if (!seat) return fail(res, 403, 'bad_token');
      seat.lastSeen = Date.now();
      if (url.searchParams.get('mirror') === '1') seat.supportsMirror = true;
      room.expireMirrors();
      social.touch(seat.account);
      return json(res, 200, { state: room.serialize(seat) });
    }

    if (path === '/api/room/dan-invite' && req.method === 'POST') {
      const { room, seat } = await context(req);
      if (!account || account.handle !== seat.account) return fail(res, 403, '请先登录好友账号');
      room.expireMirrors();
      if (!room.dan || room.phase !== 'mirrors' || room.currentRound !== 0 || room.maxSeats !== 1
          || room.hostSeat !== seat.seat) return fail(res, 409, '只能在第一首开始前邀请好友');
      room.maxSeats = 2;
      room.phase = 'lobby';
      room.mirrorEndsAt = 0;
      seat.ready = false;
      room.touch();
      return json(res, 200, { state: room.serialize(seat) });
    }

    if (path === '/api/room/ready' && req.method === 'POST') {
      const { room, seat, body } = await context(req);
      room.setReady(seat, body.ready);
      return json(res, 200, { state: room.serialize(seat) });
    }

    // 房主「不等了」：把人数上限改成当前在场人数，立刻开选谱
    // （4 人房只来了 3 个，又不想干等时用）
    if (path === '/api/room/shrink' && req.method === 'POST') {
      const { room, seat } = await context(req);
      const result = room.shrinkToPresent(seat);
      if (result.error) return fail(res, 409, result.error);
      console.log(`[room ${room.code}] 房主改成 ${result.maxSeats} 人局`);
      return json(res, 200, { state: room.serialize(seat) });
    }

    // 一方已经进曲库并选中这一首，就等按「开始」
    if (path === '/api/room/armed' && req.method === 'POST') {
      const { room, seat, body } = await context(req);
      const result = room.arm(seat, body.ok !== false, (body.note || '').toString().slice(0, 120));
      if (result.error) return fail(res, 409, result.error);
      console.log(`[room ${room.code}] ${seat.name} 就位=${body.ok !== false}`);
      return json(res, 200, { state: room.serialize(seat) });
    }

    if (path === '/api/room/mirror' && req.method === 'POST') {
      const { room, seat, body } = await context(req);
      const result = room.setMirror(seat, body);
      if (result.error) return fail(res, 409, result.error);
      return json(res, 200, { state: room.serialize(seat) });
    }

    if (path === '/api/room/pick' && req.method === 'POST') {
      const { room, seat, body } = await context(req);
      const chart = library.get(body.chartId);
      if (!chart) return fail(res, 404, 'chart_not_found');
      const result = room.pick(seat, chart, body.difficulty);
      if (result.error) return fail(res, 409, result.error);
      console.log(`[room ${room.code}] ${seat.name} 选了《${chart.title}》`);
      return json(res, 200, { state: room.serialize(seat) });
    }

    if (path === '/api/room/round-result' && req.method === 'POST') {
      const { room, seat, body } = await context(req);
      const round = room.rounds[room.currentRound];
      if (!round || !round.startAt || body.roundIndex !== round.index || body.startAt !== round.startAt) {
        return fail(res, 409, 'round_mismatch');
      }
      if (!Number.isFinite(body.achievement) || body.achievement < 0 || body.achievement > 101
          || !Number.isSafeInteger(body.dxScore) || body.dxScore < 0) {
        return fail(res, 400, 'invalid_result');
      }
      const existing = round.submissions.find((item) => item.seat === seat.seat);
      const score = { achievement: round2(body.achievement), dxScore: body.dxScore, difficulty: round.difficulty };
      if (room.dan) {
        score.judgements = danJudgements(body);
        if (!score.judgements) return fail(res, 400, '无法读取 AstroDX 的 Great、Good、Miss 统计');
      }
      if (existing) {
        if (existing.achievement !== score.achievement || existing.dxScore !== score.dxScore
            || (room.dan && Object.keys(score.judgements).some((key) => existing.judgements[key] !== score.judgements[key]))) {
          return fail(res, 409, 'result_already_submitted');
        }
        if (!room.solo && round.status === 'settled' && room.seats.some((player) => player.account)) social.record(room, round);
        return json(res, 200, { state: room.serialize(seat), score });
      }
      if (Date.now() < round.startAt) return fail(res, 409, 'round_not_started');
      const result = room.submit(seat, score);
      if (result.error) return fail(res, 409, result.error);
      if (round.status === 'settled') {
        if (!room.solo && room.seats.some((player) => player.account)) social.record(room, round);
        persistMatch(room, round);
      }
      return json(res, 200, { state: room.serialize(seat), score });
    }

    if (path === '/api/room/score' && req.method === 'POST') {
      const { room, seat, body } = await context(req);
      const round = room.rounds[room.currentRound];
      if (!round) return fail(res, 409, '没有进行中的曲目');

      let achievement;
      let dxScore;
      let difficulty = null;
      let stale = false;
      let manual = Boolean(body.manual);
      let note = null;

      if (typeof body.achievement === 'number') {
        achievement = round2(body.achievement);
        manual = true;
        note = '手动填写';
      } else {
        if (!body.cache) return fail(res, 400, 'missing_cache');
        let post;
        let pre = null;
        try {
          post = decodeCache(Buffer.from(String(body.cache), 'base64'));
        } catch (error) {
          return fail(res, 400, `cache 解析失败：${error.message}`);
        }
        const found = findRecord(post.data, { title: body.title, difficulty: body.difficulty });
        if (!found.record) return fail(res, 409, 'record_not_found');
        achievement = found.record.achievement;
        dxScore = found.record.dxScore;
        difficulty = found.record.difficulty;

        if (body.preCache) {
          try {
            pre = decodeCache(Buffer.from(String(body.preCache), 'base64'));
          } catch {
            pre = null;
          }
        }
        if (pre) {
          const before = findRecord(pre.data, { title: body.title, difficulty: body.difficulty });
          if (before.record && before.record.achievement >= achievement - 0.0001) {
            stale = true;
            note = `本次未刷新历史最佳（缓存里是最好成绩 ${before.record.achievement}%）`;
          }
        }
      }

      if (!(achievement > 0)) return fail(res, 400, 'achievement 无效');

      const result = room.submit(seat, {
        achievement: round2(achievement),
        dxScore: typeof dxScore === 'number' ? dxScore : undefined,
        difficulty: difficulty || room.rounds[room.currentRound].difficulty,
        stale,
        manual,
        note,
      });
      if (result.error) return fail(res, 409, result.error);

      console.log(`[room ${room.code}] ${seat.name} 上报 ${achievement}%${stale ? '（未刷新）' : ''}`);
      if (round.status === 'settled') persistMatch(room, round);

      return json(res, 200, {
        state: room.serialize(seat),
        score: {
          achievement: round2(achievement),
          dxScore,
          difficulty: difficulty || room.rounds[room.currentRound].difficulty,
          stale,
          manual,
          note,
        },
      });
    }

    if (path === '/api/room/next' && req.method === 'POST') {
      const { room, seat } = await context(req);
      const result = room.ack(seat);
      if (result.error) return fail(res, 409, result.error);
      return json(res, 200, { state: room.serialize(seat) });
    }

    // ---- 自动开局宏：坐标改了立刻生效，客户端每轮都会重新拉 ----
    if (path === '/api/macro') {
      if (req.method === 'GET') return json(res, 200, { macro: macro.current });
      const body = await readJson(req);
      macro.save(body.macro || body);
      console.log('[adxlink] 宏已更新：', JSON.stringify(macro.current.steps));
      return json(res, 200, { macro: macro.current });
    }

    // ---- 客户端回传截图，方便远程校准坐标 ----
    if (path === '/api/room/shot' && req.method === 'POST') {
      const body = await readJson(req);
      const name = macro.saveShot(body.room, body.label, body.png);
      console.log(`[adxlink] 收到截图 ${name}（房间 ${body.room || '-'}，${body.note || ''}）`);
      return json(res, 200, { ok: true, name });
    }

    if (path === '/api/room/log' && req.method === 'POST') {
      const body = await readJson(req);
      const name = macro.saveLog(body.room, body.name, body.text);
      console.log(`[adxlink] 收到诊断文件 ${name}（${Math.round(String(body.text || '').length / 1024)} KB）`);
      return json(res, 200, { ok: true, name });
    }

    if (path === '/api/shots') {
      return json(res, 200, { shots: macro.listShots(Number(url.searchParams.get('limit') || 12)) });
    }

    if (path.startsWith('/api/shots/')) {
      const file = macro.shotPath(path.slice('/api/shots/'.length));
      if (!file) return fail(res, 404, 'shot_not_found');
      return sendFile(res, file, 'image/png');
    }

    if (path === '/api/room/leave' && req.method === 'POST') {
      const body = await readJson(req);
      const room = rooms.get(body.code);
      if (!room) return json(res, 200, { ok: true });
      const seat = room.seatOf(body.token);
      if (seat) {
        room.seats = room.seats.filter((s) => s !== seat);
        room.seats.forEach((s) => { s.ready = false; });
        if (room.seats.length === 0) {
          rooms.rooms.delete(room.code);
          console.log(`[room ${room.code}] 已解散`);
        } else {
          // 房主走了就顺位交给下一个人
          if (room.hostSeat === seat.seat) room.hostSeat = room.seats[0].seat;
          // 对局打到一半跑了一个，其他人没必要干等 —— 直接关房
          if (room.phase !== 'lobby') room.close(`${seat.name}离开了房间`);
          else { room.phase = 'lobby'; room.touch(); }
        }
      }
      return json(res, 200, { ok: true });
    }

    if (path === '/api/matches') {
      return json(res, 200, { matches: readMatches().slice(-Number(url.searchParams.get('limit') || 30)) });
    }

    if (path === '/api/rooms') {
      return json(res, 200, {
        rooms: rooms.summary().map((room) => {
          const live = rooms.get(room.code);
          return {
            ...room,
            seats: live ? live.seats.length : room.players.length,
            maxSeats: live ? live.maxSeats : room.maxSeats,
            totalRounds: live ? live.totalRounds : room.totalRounds,
            joinable: Boolean(live && live.phase === 'lobby' && live.seats.length < live.maxSeats),
            picks: live ? live.playlist.length : 0,
          };
        }),
      });
    }

    if (path === '/api/admin/upload' && req.method === 'POST') {
      if (!ADMIN_TOKEN || url.searchParams.get('token') !== ADMIN_TOKEN) return fail(res, 403, 'bad_admin_token');
      const name = (url.searchParams.get('name') || `chart-${Date.now()}.adx`).replace(/[\\/:*?"<>|]/g, '_');
      const chunks = [];
      let size = 0;
      for await (const chunk of req) {
        size += chunk.length;
        if (size > 200 * 1024 * 1024) return fail(res, 413, 'too_large');
        chunks.push(chunk);
      }
      const buffer = Buffer.concat(chunks);
      if (buffer.length === 0) return fail(res, 400, 'empty');
      mkdirSync(CHARTS_DIR, { recursive: true });
      if (library.pack && existsSync(join(CHARTS_DIR,name))) return fail(res,409,'pack_exists');
      writeFileSync(join(CHARTS_DIR, name), buffer);
      const count = library.scan();
      social.configurePack(library);
      console.log(`[adxlink] 上传 ${name}（${(buffer.length / 1048576).toFixed(1)}MB）→ 曲库 ${count}`);
      return json(res, 200, { ok: true, charts: library.list() });
    }

    if (path === '/api/admin/rescan' && req.method === 'POST') {
      if (!ADMIN_TOKEN || url.searchParams.get('token') !== ADMIN_TOKEN) return fail(res, 403, 'bad_admin_token');
      const count = library.scan();
      social.configurePack(library);
      return json(res, 200, { ok: true, charts: library.list(), count });
    }

    return fail(res, 404, 'not_found');
  } catch (error) {
    if (error instanceof HttpError || error instanceof SocialError) return fail(res, error.status, error.message);
    console.error('[adxlink] 处理失败', req.method, path, error);
    return fail(res, 500, error.message || 'internal_error');
  } finally {
    if (process.env.ADX_LOG_REQUESTS) {
      console.log(`${req.method} ${path} ${res.statusCode} ${Date.now() - started}ms`);
    }
  }
});

server.listen(PORT, HOST, () => {
  console.log(`[adxlink] 监听 http://${HOST}:${PORT}`);
  console.log(`[adxlink] 网页管理：http://127.0.0.1:${PORT}/`);
  if (ADMIN_TOKEN) console.log('[adxlink] 管理接口已启用 token 保护');
});

// ------------------------------------------------------------------ helpers

async function context(req) {
  const body = await readJson(req);
  const room = rooms.get(body.code);
  if (!room) throw new HttpError(404, 'room_not_found');
  const seat = room.seatOf(body.token);
  if (!seat) throw new HttpError(403, 'bad_token');
  seat.lastSeen = Date.now();
  return { room, seat, body };
}

class HttpError extends Error {
  constructor(status, message) {
    super(message);
    this.status = status;
  }
}

async function readJson(req) {
  const chunks = [];
  let size = 0;
  for await (const chunk of req) {
    size += chunk.length;
    if (size > MAX_BODY) throw new HttpError(413, 'body_too_large');
    chunks.push(chunk);
  }
  if (chunks.length === 0) return {};
  try {
    return JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } catch {
    throw new HttpError(400, 'bad_json');
  }
}

function json(res, status, payload) {
  const text = JSON.stringify(payload);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(text),
    'Cache-Control': 'no-store',
    'Access-Control-Allow-Origin': '*',
  });
  res.end(text);
}

function send(res, status, payload) {
  res.writeHead(status, { 'Access-Control-Allow-Origin': '*' });
  res.end(payload == null ? '' : payload);
}

function fail(res, status, message) {
  return json(res, status, { error: message });
}

function sendFile(res, file, contentType) {
  if (!existsSync(file)) return fail(res, 404, 'not_found');
  const data = readFileSync(file);
  res.writeHead(200, { 'Content-Type': contentType, 'Content-Length': data.length });
  res.end(data);
}

function round2(value) {
  return Math.round(Number(value) * 10000) / 10000;
}

function readMatches() {
  try {
    if (!existsSync(matchesFile)) return [];
    const data = JSON.parse(readFileSync(matchesFile, 'utf8'));
    if (Array.isArray(data)) return data;
    // 兼容旧版本写下的 {"matches":[...]} 或「房间:轮次 → 结果」结构
    if (data && Array.isArray(data.matches)) return data.matches;
    if (data && typeof data === 'object') return Object.values(data).filter((item) => item && typeof item === 'object');
    return [];
  } catch {
    return [];
  }
}

function persistMatch(room, round) {
  if (room.solo) return;
  // 记录只是留档，写失败绝不能影响上报结果
  try {
  const record = {
    at: new Date().toISOString(),
    room: room.code,
    round: round.index,
    title: round.title,
    difficulty: round.difficulty,
    level: round.level || null,
    result: round.result,
    standings: room.standings(),
    charts: room.revealedPlaylist.map((p) => p.title),
  };
  const all = readMatches();
  all.push(record);
  writeFileSync(matchesFile, JSON.stringify(all.slice(-500), null, 2));
  } catch (error) {
    console.warn('[adxlink] 写对局记录失败:', error.message);
  }
}

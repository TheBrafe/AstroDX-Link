import { createHash, randomBytes, scrypt as deriveKey, timingSafeEqual } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { promisify } from 'node:util';
import { bestRating } from './rating.mjs';

const scrypt = promisify(deriveKey);
const digest = (value) => createHash('sha256').update(value).digest('hex');
const onlineWindow = 45_000;
const sessionAge = 30 * 86400_000;

export class SocialError extends Error {
  constructor(status, reason) {
    super(reason);
    this.status = status;
  }
}

export class Social {
  constructor(dataDir, rooms) {
    this.db = new DatabaseSync(join(dataDir, 'accounts.sqlite'), { enableForeignKeyConstraints: true });
    this.rooms = rooms;
    this.online = new Map();
    this.invites = new Map();
    this.authWork = 0;
    try { this.metadata = JSON.parse(readFileSync(join(dataDir, 'rating-charts.json'), 'utf8')); }
    catch (error) { if (error.code !== 'ENOENT') throw error; this.metadata = {}; }
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      CREATE TABLE IF NOT EXISTS accounts (
        handle TEXT PRIMARY KEY, name TEXT NOT NULL, salt TEXT NOT NULL, hash TEXT NOT NULL,
        rating INTEGER NOT NULL DEFAULT 0
      );
      CREATE TABLE IF NOT EXISTS sessions (
        digest TEXT PRIMARY KEY, handle TEXT NOT NULL REFERENCES accounts(handle), expires INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS friendships (
        low TEXT REFERENCES accounts(handle), high TEXT REFERENCES accounts(handle),
        requester TEXT NOT NULL REFERENCES accounts(handle), accepted INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY (low, high)
      );
      CREATE TABLE IF NOT EXISTS scores (
        handle TEXT REFERENCES accounts(handle), round_key TEXT, played_at INTEGER NOT NULL,
        chart_id TEXT NOT NULL, title TEXT NOT NULL, difficulty TEXT NOT NULL,
        achievement REAL NOT NULL, dx_score INTEGER NOT NULL, place INTEGER NOT NULL,
        PRIMARY KEY (handle, round_key)
      );
      CREATE INDEX IF NOT EXISTS scores_by_date ON scores(handle, played_at DESC);
    `);
  }

  user(token) {
    if (typeof token !== 'string' || !/^[a-f0-9]{64}$/.test(token)) return null;
    return this.db.prepare(`SELECT accounts.handle, name, rating FROM sessions JOIN accounts USING (handle)
      WHERE digest = ? AND expires > ?`).get(digest(token), Date.now()) || null;
  }

  async authenticate(body, register) {
    const handle = String(body.handle || '').trim().toLowerCase();
    const password = body.password;
    const name = String(body.name || handle).trim();
    if (!/^[a-z0-9_]{3,20}$/.test(handle) || typeof password !== 'string' || password.length < 8
      || Buffer.byteLength(password) > 128 || !name || name.length > 16 || /[\x00-\x1f\x7f]/u.test(name)) {
      throw new SocialError(400, '账号使用 3–20 位字母、数字或下划线，密码至少 8 位，昵称最多 16 字');
    }
    if (this.authWork >= 4) throw new SocialError(429, '请稍后再试');
    const found = this.db.prepare('SELECT salt, hash FROM accounts WHERE handle = ?').get(handle);
    if (register && found) throw new SocialError(409, '账号已存在');
    const salt = found?.salt || randomBytes(16).toString('hex');
    this.authWork++;
    let derived;
    try { derived = await scrypt(password, salt, 64, { N: 32768, maxmem: 64 * 1024 * 1024 }); }
    finally { this.authWork--; }
    if (register) {
      const added = this.db.prepare('INSERT OR IGNORE INTO accounts(handle,name,salt,hash) VALUES (?,?,?,?)')
        .run(handle, name, salt, derived.toString('hex'));
      if (!added.changes) throw new SocialError(409, '账号已存在');
    } else if (!found || !timingSafeEqual(derived, Buffer.from(found.hash, 'hex'))) {
      throw new SocialError(401, '账号或密码不正确');
    }
    const token = randomBytes(32).toString('hex');
    this.db.prepare('DELETE FROM sessions WHERE expires <= ?').run(Date.now());
    this.db.prepare('INSERT INTO sessions VALUES (?,?,?)').run(digest(token), handle, Date.now() + sessionAge);
    return { token, ...this.user(token) };
  }

  logout(token, user) {
    this.db.prepare('DELETE FROM sessions WHERE digest = ?').run(digest(token));
    this.online.delete(user.handle);
    return { ok: true };
  }

  snapshot(user) {
    const now = Date.now();
    this.touch(user.handle);
    for (const [handle, expires] of this.online) if (expires < now) this.online.delete(handle);
    const links = this.db.prepare(`SELECT handle, name, rating, accepted, requester FROM friendships
      JOIN accounts ON handle = CASE WHEN low = ? THEN high ELSE low END WHERE low = ? OR high = ?`)
      .all(user.handle, user.handle, user.handle);
    const friends = links.filter((row) => row.accepted).map(({ handle, name, rating }) => ({
      handle, name, rating, online: this.isOnline(handle),
    })).sort((a, b) => Number(b.online) - Number(a.online) || a.name.localeCompare(b.name));
    const requests = links.filter((row) => !row.accepted && row.requester !== user.handle);
    const invites = [];
    for (const [key, invite] of this.invites) {
      const room = this.rooms.get(invite.code);
      if (invite.expires <= now || room?.phase !== 'lobby' || room.seats.length >= room.maxSeats
        || !room.seats.some((seat) => seat.account === invite.from)) {
        this.invites.delete(key);
      } else if (invite.target === user.handle) invites.push(invite);
    }
    return { user, friends, requests, invites };
  }

  isOnline(handle) {
    return (this.online.get(handle) || 0) > Date.now();
  }

  touch(handle) {
    if (handle) this.online.set(handle, Date.now() + onlineWindow);
  }

  pair(user, target) {
    if (typeof target !== 'string' || target === user.handle
      || !this.db.prepare('SELECT 1 FROM accounts WHERE handle = ?').get(target)) {
      throw new SocialError(404, '未找到该玩家');
    }
    return [user.handle, target].sort();
  }

  friend(user, target) {
    const [low, high] = this.pair(user, target);
    return this.db.prepare('SELECT * FROM friendships WHERE low = ? AND high = ?').get(low, high);
  }

  request(user, target) {
    const [low, high] = this.pair(user, target);
    this.db.prepare('INSERT OR IGNORE INTO friendships(low,high,requester) VALUES (?,?,?)')
      .run(low, high, user.handle);
    return { ok: true };
  }

  reply(user, target, accept) {
    const [low, high] = this.pair(user, target);
    const action = accept ? 'UPDATE friendships SET accepted = 1' : 'DELETE FROM friendships';
    this.db.prepare(`${action} WHERE low = ? AND high = ? AND requester = ? AND accepted = 0`)
      .run(low, high, target);
    return { ok: true };
  }

  invite(user, target, room, seat) {
    if (!room || seat?.account !== user.handle || room.phase !== 'lobby' || room.seats.length >= room.maxSeats) {
      throw new SocialError(409, '房间暂时无法邀请');
    }
    if (!this.friend(user, target)?.accepted || !this.isOnline(target)) throw new SocialError(409, '好友当前不在线');
    if (room.seats.some((player) => player.account === target)) throw new SocialError(409, '好友已经在房间');
    this.invites.set(`${target}:${room.code}`, {
      target, code: room.code, from: user.handle, name: user.name, expires: Date.now() + 60_000,
    });
    return { ok: true };
  }

  answerInvite(user, code, accept) {
    const key = `${user.handle}:${code}`;
    const invite = this.invites.get(key);
    this.invites.delete(key);
    if (!accept) return { ok: true };
    const room = this.rooms.get(code);
    if (!invite || invite.expires <= Date.now() || !room?.seats.some((seat) => seat.account === invite.from)) {
      throw new SocialError(409, '邀请已失效');
    }
    const result = room.addSeat(user.name, user.handle);
    if (result.error) throw new SocialError(409, result.error);
    return { token: result.seat.token, state: room.serialize(result.seat) };
  }

  scoredRows(handle) {
    const rows = this.db.prepare(`SELECT * FROM scores WHERE handle = ? ORDER BY played_at DESC`).all(handle);
    return rows.map((row) => {
      const metadata = this.metadata[row.chart_id];
      return { ...row, constant: metadata?.[row.difficulty] ?? null };
    });
  }

  history(user, query) {
    const target = String(query.target || user.handle).trim().toLowerCase();
    if (target !== user.handle && !this.friend(user, target)?.accepted) throw new SocialError(403, '仅可查看本人和好友的战绩');
    const rows = this.scoredRows(target);
    const offset = Math.max(0, Math.min(100000, Number.parseInt(query.offset, 10) || 0));
    const keyword = String(query.keyword || '').trim().toLowerCase().slice(0, 80);
    const matches = keyword ? rows.filter((row) => row.title.toLowerCase().includes(keyword)) : rows;
    return { history: matches.slice(offset, offset + 30), next: offset + 30 < matches.length ? offset + 30 : null,
      rating: bestRating(rows) };
  }

  importScores(user, records, catalog) {
    if (!Array.isArray(records) || records.length > 500) throw new SocialError(400, '成绩列表无效');
    const normalize = (value) => String(value || '').normalize('NFKC').trim().toLowerCase();
    const byTitle = new Map();
    const byHash = new Map();
    const rankable = catalog.filter((chart) => chart.playable && !this.metadata[chart.id]?.utage);
    for (const chart of rankable) {
      for (const [index, key] of [[byTitle, normalize(chart.title)], [byHash, chart.contentHash]]) {
        if (!key) continue;
        const group = index.get(key) || [];
        group.push(chart);
        index.set(key, group);
      }
    }
    const upsert = this.db.prepare(`INSERT INTO scores VALUES (?,?,?,?,?,?,?,?,0)
      ON CONFLICT(handle, round_key) DO UPDATE SET played_at=excluded.played_at, achievement=excluded.achievement,
        dx_score=excluded.dx_score WHERE excluded.achievement > scores.achievement
        OR (excluded.achievement = scores.achievement AND excluded.dx_score > scores.dx_score)`);
    const now = Date.now();
    let updated = 0;
    let matched = 0;
    this.db.exec('BEGIN');
    try {
      for (const record of records) {
        if (!record || !Number.isFinite(record.achievement) || record.achievement <= 0 || record.achievement > 101
          || !Number.isSafeInteger(record.dxScore) || record.dxScore < 0 || record.dxScore > 1000000) continue;
        const byExactContent = byHash.get(record.contentHash);
        let candidates = byExactContent || byTitle.get(normalize(record.title)) || [];
        candidates = candidates.filter((chart) => Number.isFinite(this.metadata[chart.id]?.[record.difficulty])
          && chart.difficulties.some((diff) => diff.name === record.difficulty));
        if (!byExactContent) {
          if (!record.artist || !record.level) continue;
          candidates = candidates.filter((chart) => normalize(chart.artist) === normalize(record.artist)
            && chart.difficulties.some((diff) => diff.name === record.difficulty && normalize(diff.level) === normalize(record.level)));
        }
        if (candidates.length !== 1) continue;
        const [chart] = candidates;
        matched++;
        updated += upsert.run(user.handle, `local:${chart.id}:${record.difficulty}`, now, chart.id, chart.title,
          record.difficulty, record.achievement, record.dxScore).changes;
      }
      const rating = bestRating(this.scoredRows(user.handle)).total;
      this.db.prepare('UPDATE accounts SET rating = ? WHERE handle = ?').run(rating, user.handle);
      this.db.exec('COMMIT');
      return { matched, updated, skipped: records.length - matched, rating };
    } catch (error) {
      this.db.exec('ROLLBACK');
      throw error;
    }
  }

  record(room, round) {
    const insert = this.db.prepare('INSERT OR IGNORE INTO scores VALUES (?,?,?,?,?,?,?,?,?)');
    const update = this.db.prepare('UPDATE accounts SET rating = ? WHERE handle = ?');
    const key = `${room.code}:${room.createdAt}:${round.index}`;
    this.db.exec('BEGIN');
    try {
      round.result.entries.forEach((entry, index) => {
        const player = room.seats.find((seat) => seat.seat === entry.seat);
        if (!player?.account || !round.submissions.some((submission) => submission.seat === entry.seat)) return;
        insert.run(player.account, key, Date.now(), round.chartId, round.title,
          round.difficulty, entry.achievement, entry.dxScore, index + 1);
        update.run(bestRating(this.scoredRows(player.account)).total, player.account);
      });
      this.db.exec('COMMIT');
    } catch (error) {
      this.db.exec('ROLLBACK');
      throw error;
    }
  }
}

/**
 * 房间状态机
 *
 * 大厅 → 选谱（每人轮流/连选 N 首）→ 逐首开赛（服务端下发谱面）→ 全员上报成绩 → 服务端结算
 * 「对局中不比较分数」：只有这一首打完、所有座位都上报之后才出结果。
 *
 * 座位数不再固定 2：2 人 1v1、3 人拼歌、4 人混战共用同一套状态机，
 * 区别只在 maxSeats / picksPerPlayer / pickMode 三个参数。
 */
import { randomBytes } from 'node:crypto';
import { normalizeDifficulty } from './cache.mjs';
import { drawSongs } from './random-songs.mjs';
import { DAN_SONGS, settleDan } from './dan.mjs';

/** 一局最多几首：4 人 × 每人 3 首正好 12 首，再长就没人打得完了 */
export const MAX_ROUNDS = 12;
/** 一个房间最多几个人 */
export const MAX_SEATS = 4;

function code6() {
  const alphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
  const bytes = randomBytes(6);
  let out = '';
  for (let i = 0; i < 6; i++) out += alphabet[bytes[i] % alphabet.length];
  return out;
}

function token() {
  return randomBytes(16).toString('hex');
}

function clampInt(value, min, max) {
  const number = Math.floor(Number(value));
  if (!Number.isFinite(number)) return min;
  return Math.min(Math.max(number, min), max);
}

/** 洗牌（Fisher-Yates）；只有开了「随机出场顺序」才会走 */
function shuffle(list) {
  for (let i = list.length - 1; i > 0; i--) {
    const j = randomBytes(1)[0] % (i + 1);
    const tmp = list[i];
    list[i] = list[j];
    list[j] = tmp;
  }
}

export class Room {
  constructor(name, options = {}) {
    this.code = code6();
    this.createdAt = Date.now();
    this.updatedAt = this.createdAt;
    this.rev = 1;
    this.phase = 'lobby';                 // lobby | picking | mirrors | preparing | playing | settled | done | closed
    this.seats = [];
    this.nextSeatId = 0;
    // 房主走了就顺位交给下一个人（否则没人能改人数/开下一局）
    this.hostSeat = 0;

    // ---- 模式 ----
    // maxSeats：2 = 1v1，3 = 三人拼歌，4 = 四人混战
    // picksPerPlayer：每人选几首（总曲目数 = maxSeats × picksPerPlayer，封顶 MAX_ROUNDS）
    // pickMode：turn = 轮流各选一首；block = 一个人先把 N 首选完再换下一个人
    // shufflePlay：选完之后把出场顺序打乱（选歌顺序不变，只是打乱先后）
    this.dan = options.dan ? { ...options.dan, remaining: options.dan.life, played: 0, failed: false } : null;
    this.solo = options.solo === true;
    this.maxSeats = this.dan || this.solo ? 1 : clampInt(options.maxSeats ?? 2, 2, MAX_SEATS);
    let picks = this.solo ? 1 : clampInt(options.picksPerPlayer ?? 1, 1, 3);
    while (picks > 1 && this.maxSeats * picks > MAX_ROUNDS) picks--;
    this.picksPerPlayer = picks;
    this.pickMode = options.pickMode === 'block' ? 'block' : 'turn';
    this.shufflePlay = Boolean(options.shufflePlay);
    this.randomFilter = options.randomFilter ?? null;
    this.randomPool = options.randomPool;
    this.mirrorEndsAt = 0;

    this.playlist = [];                   // [{index, by, chartId, title, difficulty}]
    this.pickSeq = [];
    this.rounds = [];
    this.history = [];                    // 每打完一首就追加一条，随时可查
    this.totals = new Map();              // seat -> {ach, dx, charts, wins}
    this.hostName = name;
    // 全员都准备好（已进曲库、已选中这首）之后，再统一等这么久才按「开始」
    // —— 这点余量只用来吸收网络往返，不用来等游戏加载。
    this.armDelayMs = 4000;
    // 从「轮到这一首」到「全员都准备好」最多等这么久，超时就关房
    // 人越多越要给足时间：4 台机器各自重启游戏、进曲库
    const defaultArmTimeout = 75000 + 15000 * Math.max(0, this.maxSeats - 2);
    this.armTimeoutMs = clampInt(options.armTimeoutMs || defaultArmTimeout, 15000, 240000);
    this.closeReason = '';
    this.closedAt = 0;
    this.lastRoundAt = 0;
  }

  touch() {
    this.updatedAt = Date.now();
    this.rev++;
  }

  seatOf(tok) {
    return this.seats.find((s) => s.token === tok) || null;
  }

  addSeat(name, account = null) {
    if (this.seats.length >= this.maxSeats) {
      return { error: this.seats.length >= MAX_SEATS ? '房间已满' : `这间是 ${this.maxSeats} 人房，已经满了` };
    }
    if (this.phase !== 'lobby') return { error: '对局已经开始，无法加入' };
    if (account && this.seats.some((seat) => seat.account === account)) return { error: '该账号已经在房间' };
    const seat = {
      seat: this.nextSeatId++,
      name: (name || `玩家${this.seats.length + 1}`).slice(0, 16),
      account,
      token: token(),
      ready: false,
      lastSeen: Date.now(),
      joinedAt: Date.now(),
    };
    if (this.dan) seat.dan = this.seats.length ? { ...this.dan } : this.dan;
    this.seats.push(seat);
    this.totals.set(seat.seat, { ach: 0, dx: 0, charts: 0, wins: 0 });
    this.touch();
    return { seat };
  }

  /** 在线判定：25 秒没心跳就算掉线（不清座位，方便重连） */
  online(seat) {
    return Date.now() - seat.lastSeen < 25000;
  }

  /** 有明确异常就立刻关房，并把原因留给客户端显示 */
  close(reason) {
    if (this.phase === 'closed') return;
    this.phase = 'closed';
    this.closeReason = reason || '房间已关闭';
    this.closedAt = Date.now();
    this.touch();
    console.log(`[room ${this.code}] 关闭：${this.closeReason}`);
  }

  setReady(seat, ready) {
    if (this.phase !== 'lobby') return;
    seat.ready = Boolean(ready);
    this.touch();
    this.maybeStartPicking();
  }

  /**
   * 人齐 + 全员准备 → 开始选谱。
   *
   * 4 人房只来了 3 个人时**不会**自己开：等房主点「就我们 N 人开打」把人数改小，
   * 或者继续等人。这样「4 人拼歌」不会悄悄变成 3 人局。
   */
  maybeStartPicking() {
    if (this.phase !== 'lobby') return;
    if (this.seats.length < this.maxSeats) return;
    if (!this.seats.every((s) => s.ready)) return;
    if (!this.randomFilter) {
      this.beginPicking();
      return;
    }
    if (this.dan && this.playlist.length === DAN_SONGS) {
      this.beginRound(0);
      return;
    }
    const pool = this.randomPool(this.randomFilter);
    const count = this.dan ? DAN_SONGS : this.seats.length;
    if (pool.length < count) {
      this.close(`符合条件的歌曲只有 ${pool.length} 首，需要 ${count} 首`);
      return;
    }
    this.playlist = drawSongs(pool, count);
    this.beginRound(0);
  }

  /** 房主可以「不等了」：把人数的上限改成当前在场人数，然后立刻开始 */
  shrinkToPresent(seat) {
    if (this.phase !== 'lobby') return { error: '对局已经开始' };
    if (seat.seat !== this.hostSeat) return { error: '只有房主能改人数' };
    if (this.seats.length < 2 && !this.dan) return { error: '至少要有 2 个人' };
    if (this.dan && this.seats.length === 1) seat.ready = true;
    this.maxSeats = this.seats.length;
    this.touch();
    this.maybeStartPicking();
    return { ok: true, maxSeats: this.maxSeats };
  }

  beginPicking() {
    this.phase = 'picking';
    this.pickSeq = [];
    if (this.pickMode === 'block') {
      // 一个人连选 N 首，再换下一个人
      for (const s of this.seats) {
        for (let i = 0; i < this.picksPerPlayer; i++) this.pickSeq.push(s.seat);
      }
    } else {
      // 轮流：一人一首，转 N 圈
      for (let i = 0; i < this.picksPerPlayer; i++) {
        for (const s of this.seats) this.pickSeq.push(s.seat);
      }
    }
    this.touch();
  }

  get currentPicker() {
    if (this.phase !== 'picking') return null;
    return this.pickSeq[this.playlist.length] ?? null;
  }

  get totalRounds() {
    if (this.dan) return DAN_SONGS;
    if (this.randomFilter) return this.playlist.length || this.maxSeats;
    return this.pickSeq.length || this.maxSeats * this.picksPerPlayer;
  }

  get revealsSongsInOrder() {
    return Boolean(this.dan);
  }

  get revealedPlaylist() {
    return this.revealsSongsInOrder ? this.playlist.slice(0, (this.currentRound ?? -1) + 1) : this.playlist;
  }

  pick(seat, chart, difficulty) {
    if (this.phase !== 'picking') return { error: '现在不是选谱阶段' };
    if (this.currentPicker !== seat.seat) return { error: '还没轮到你选谱' };
    if (!chart) return { error: '谱面不存在' };
    this.playlist.push({
      index: this.playlist.length,
      by: seat.seat,
      chartId: chart.id,
      title: chart.title,
      artist: chart.artist,
      difficulty: normalizeDifficulty(difficulty) || 'master',
    });
    this.touch();
    if (this.playlist.length === this.pickSeq.length) {
      if (this.shufflePlay) {
        shuffle(this.playlist);
        this.playlist.forEach((item, index) => { item.index = index; });
      }
      this.beginRound(0);
    }
    return { ok: true };
  }

  beginRound(index) {
    if ((index !== 0 && !this.revealsSongsInOrder) || !this.seats.every((seat) => seat.supportsMirror)) {
      this.startRound(index);
      return;
    }
    this.currentRound = index;
    this.phase = 'mirrors';
    this.mirrorEndsAt = Date.now() + 45000;
    for (const seat of this.seats) seat.mirrorsConfirmed = false;
    this.touch();
  }

  expireMirrors(now = Date.now()) {
    if (this.phase === 'mirrors' && now >= this.mirrorEndsAt) this.startRound(this.currentRound);
  }

  setMirror(seat, body) {
    this.expireMirrors();
    if (this.phase !== 'mirrors') return { error: '镜像设置阶段已结束' };
    if (this.revealsSongsInOrder && (body.confirm !== true || body.index !== undefined)
        && body.index !== this.currentRound) return { error: '只能设置当前曲目的镜像' };
    seat.mirrors ??= Array(this.playlist.length).fill(0);
    if (body.confirm === true) {
      seat.mirrorsConfirmed = true;
    } else {
      const { index, mirror } = body;
      if (seat.mirrorsConfirmed) return { error: '已确认镜像设置' };
      if (!Number.isInteger(index) || index < 0 || index >= this.playlist.length
          || !Number.isInteger(mirror) || mirror < 0 || mirror > 3) return { error: '无效的镜像设置' };
      seat.mirrors[index] = mirror;
    }
    this.touch();
    if (this.seats.every((player) => player.mirrorsConfirmed)) this.startRound(this.currentRound);
    return { ok: true };
  }

  /**
   * 轮到某一首：进入 preparing。
   *
   * 这一阶段每个人各自拉起游戏、进曲库、选中同一首，**选好之后上报 armed**。
   * 等服务端收齐所有人的 armed，才统一下发 startAt（= 现在 + armDelayMs），
   * 所有人在同一个服务端时刻按「开始」—— 这样不依赖谁的机器快、谁的加载慢，
   * 歌是真的同一秒开始。
   */
  startRound(index) {
    const pick = this.playlist[index];
    if (!pick) { this.phase = 'done'; this.touch(); return; }
    this.phase = 'preparing';
    this.currentRound = index;
    this.lastRoundAt = Date.now();
    if (!this.rounds[index]) {
      this.rounds[index] = {
        index,
        chartId: pick.chartId,
        title: pick.title,
        difficulty: pick.difficulty,
        pickedBy: pick.by,
        status: 'preparing',
        preparedAt: Date.now(),
        startAt: null,
        armed: [],
        submissions: [],
        acks: [],
        result: null,
      };
    }
    this.touch();
  }

  /**
   * 一个人准备好（已经在曲库里选中这一首，就等按开始）。
   * ok=false 表示自动流程走不下去，这一局没法同步开始 —— 直接关房说明原因。
   */
  arm(seat, ok, note) {
    if (this.phase !== 'preparing') return { error: '现在不是准备阶段' };
    const round = this.rounds[this.currentRound];
    if (!round || round.status !== 'preparing') return { error: '这一首已经开始' };
    const existing = round.armed.find((a) => a.seat === seat.seat);
    if (existing) { existing.ok = Boolean(ok); existing.note = note || ''; existing.at = Date.now(); }
    else round.armed.push({ seat: seat.seat, ok: Boolean(ok), note: note || '', at: Date.now() });
    this.touch();

    if (!ok) {
      this.close(`${seat.name}没能准备好这一首${note ? '：' + note : ''}`);
      return { ok: true, closed: true };
    }
    const everyone = this.seats.every((s) => round.armed.some((a) => a.seat === s.seat && a.ok));
    if (everyone) {
      round.status = 'playing';
      round.startAt = Date.now() + this.armDelayMs;
      this.phase = 'playing';
      this.touch();
      console.log(`[room ${this.code}] ${this.seats.length} 人就位，${this.armDelayMs}ms 后同时开始`);
    }
    return { ok: true };
  }

  submit(seat, payload) {
    const round = this.rounds[this.currentRound];
    if (!round) return { error: '当前没有进行中的曲目' };
    if (round.status !== 'playing') return { error: '这一首还没开始或已经结算过了' };
    if (round.submissions.some((s) => s.seat === seat.seat)) return { error: '你已经上报过了' };
    if (this.dan && !payload.judgements) return { error: '段位需要本首的判定统计' };
    round.submissions.push({ seat: seat.seat, at: Date.now(), ...payload });
    this.touch();
    this.maybeSettle();
    return { ok: true };
  }

  maybeSettle() {
    const round = this.rounds[this.currentRound];
    if (!round || round.status !== 'playing') return;
    if (round.submissions.length < this.seats.length) return;

    const entries = this.seats.map((s) => {
      const sub = round.submissions.find((x) => x.seat === s.seat);
      const ach = sub && typeof sub.achievement === 'number' ? sub.achievement : 0;
      const dx = sub && typeof sub.dxScore === 'number' ? sub.dxScore : 0;
      return {
        seat: s.seat,
        name: s.name,
        achievement: ach,
        dxScore: dx,
        difficulty: sub ? sub.difficulty : null,
        stale: Boolean(sub && sub.stale),
        manual: Boolean(sub && sub.manual),
        note: sub ? sub.note : null,
      };
    });

    entries.sort((a, b) => b.achievement - a.achievement || b.dxScore - a.dxScore);
    const top = entries[0];
    // 并列第一：达成率和 DX 分都一样才算平（3/4 人房里可能出现两个人并列）
    const winners = entries
      .filter((e) => !this.solo && e.achievement === top.achievement && e.dxScore === top.dxScore)
      .map((e) => e.seat);
    const draw = winners.length > 1;

    for (const e of entries) {
      const total = this.totals.get(e.seat);
      if (total) {
        total.ach += e.achievement;
        total.dx += e.dxScore;
        total.charts += 1;
        if (!this.solo && !draw && e.seat === top.seat) total.wins += 1;
      }
    }

    round.status = 'settled';
    round.result = {
      entries,
      winners,
      winner: this.solo || draw ? null : top.seat,
      draw,
      settledAt: Date.now(),
    };
    if (this.dan) {
      round.danBySeat = {};
      for (const submission of round.submissions) {
        const player = this.seats.find((s) => s.seat === submission.seat);
        round.danBySeat[player.seat] = settleDan(player.dan, submission.judgements);
      }
      round.result.dan = round.danBySeat[this.hostSeat];
    }
    // 打完一首记一首：不等整场结束，立刻进历史
    this.history.push({
      index: round.index,
      title: round.title,
      difficulty: round.difficulty,
      playedAt: round.result.settledAt,
      winner: round.result.winner,
      winners,
      draw,
      dan: round.result.dan,
      entries: entries.map((e) => ({
        seat: e.seat,
        name: e.name,
        achievement: e.achievement,
        dxScore: e.dxScore,
      })),
    });
    this.phase = 'settled';
    this.touch();
  }

  ack(seat) {
    const round = this.rounds[this.currentRound];
    if (this.phase !== 'settled' || round?.status !== 'settled') return { error: '还没结算' };
    if (!round.acks.includes(seat.seat)) round.acks.push(seat.seat);
    this.touch();
    if (round.acks.length >= this.seats.length) {
      const next = this.currentRound + 1;
      if (next >= this.playlist.length) {
        this.phase = 'done';
        this.currentRound = next;
        this.touch();
      } else {
        this.beginRound(next);
      }
    }
    return { ok: true };
  }

  standings() {
    const sorted = this.seats
      .map((s) => {
        const t = this.totals.get(s.seat) || { ach: 0, dx: 0, charts: 0, wins: 0 };
        return {
          seat: s.seat,
          name: s.name,
          achSum: Math.round(t.ach * 10000) / 10000,
          dxSum: t.dx,
          charts: t.charts,
          wins: t.wins || 0,
        };
      })
      .sort((a, b) => b.achSum - a.achSum || b.dxSum - a.dxSum);

    // 名次：成绩完全一样就并列
    let rank = 0;
    let prev = null;
    sorted.forEach((row, index) => {
      if (!prev || row.achSum !== prev.achSum || row.dxSum !== prev.dxSum) rank = index + 1;
      row.rank = rank;
      prev = row;
    });
    return sorted;
  }

  /** 给客户端的状态（不含别人的 token） */
  serialize(seat) {
    const round = this.rounds[this.currentRound] || null;
    const mirrorRoundIndex = this.revealsSongsInOrder && this.phase === 'mirrors' ? this.currentRound : undefined;
    const playlist = mirrorRoundIndex === undefined ? this.revealedPlaylist : [this.playlist[mirrorRoundIndex]];
    return {
      code: this.code,
      rev: this.rev,
      phase: this.phase,
      closed: this.phase === 'closed',
      closeReason: this.closeReason || '',
      picksPerPlayer: this.picksPerPlayer,
      maxSeats: this.maxSeats,
      totalRounds: this.totalRounds,
      pickMode: this.pickMode,
      shufflePlay: this.shufflePlay,
      randomFilter: this.randomFilter,
      solo: this.solo,
      dan: seat.dan || null,
      mirrorEndsAt: this.phase === 'mirrors' ? this.mirrorEndsAt : 0,
      mirrorRoundIndex,
      seats: this.seats.map((s) => ({
        seat: s.seat,
        name: s.name,
        account: s.account || undefined,
        ready: s.ready,
        mirrorsConfirmed: Boolean(s.mirrorsConfirmed),
        online: this.online(s),
      })),
      hostSeat: this.hostSeat,
      you: {
        seat: seat.seat,
        name: seat.name,
        isHost: seat.seat === this.hostSeat,
        ready: seat.ready,
        mirrorsConfirmed: Boolean(seat.mirrorsConfirmed),
      },
      picker: this.currentPicker,
      playlist: playlist.map((p) => ({
        index: p.index,
        by: p.by,
        chartId: p.chartId,
        title: p.title,
        difficulty: p.difficulty,
        mirror: this.mirrorEndsAt ? (seat.mirrors?.[p.index] ?? 0) : undefined,
        played: this.rounds[p.index] ? this.rounds[p.index].status === 'settled' : false,
      })),
      serverTime: Date.now(),
      history: this.history.map((h) => ({
        index: h.index,
        title: h.title,
        chartId: this.playlist[h.index]?.chartId,
        difficulty: h.difficulty,
        winner: h.winner,
        winners: h.winners || (h.winner == null ? [] : [h.winner]),
        draw: h.draw,
        entries: h.entries,
        dan: this.rounds[h.index]?.danBySeat?.[seat.seat] ?? h.dan,
      })),
      round: round
        ? {
            index: round.index,
            chartId: round.chartId,
            title: round.title,
            difficulty: round.difficulty,
            pickedBy: round.pickedBy,
            status: round.status,
            mirror: this.mirrorEndsAt ? (seat.mirrors?.[round.index] ?? 0) : undefined,
            startedAt: round.startedAt,
            preparedAt: round.preparedAt,
            startAt: round.startAt || 0,
            armed: round.armed.map((a) => ({ seat: a.seat, ok: a.ok, note: a.note })),
            /* 距离同时开局的剩余毫秒（负数＝已经过了） */
            startIn: typeof round.startAt === 'number' ? round.startAt - Date.now() : 0,
            submitted: round.submissions.map((s) => s.seat),
            youSubmitted: round.submissions.some((s) => s.seat === seat.seat),
            submissions: round.submissions.map((s) => ({
              seat: s.seat,
              achievement: s.achievement,
              dxScore: s.dxScore,
              difficulty: s.difficulty,
              stale: Boolean(s.stale),
              note: s.note,
            })),
            result: round.danBySeat ? { ...round.result, dan: round.danBySeat[seat.seat] } : round.result,
          }
        : null,
      standings: this.standings(),
    };
  }
}

export class RoomManager {
  constructor() {
    this.rooms = new Map();
  }

  create(name, options, account = null) {
    const room = new Room(name, options);
    const { seat } = room.addSeat(name, account);
    this.rooms.set(room.code, room);
    return { room, seat };
  }

  get(code) {
    return this.rooms.get(String(code || '').toUpperCase()) || null;
  }

  /**
   * 定时巡检：把「明显没法继续」的房间直接关掉，并写清原因。
   *
   * 触发条件都是玩家能立刻理解的异常：有人掉线、准备超时、对局卡死、房间空置。
   * 关掉后保留 2 分钟，让其他人能看到原因，再删除。
   */
  sweep(now = Date.now()) {
    for (const [code, room] of this.rooms) {
      if (room.phase === 'closed') {
        if (now - room.closedAt > 2 * 60 * 1000) this.rooms.delete(code);
        continue;
      }
      // 空房间 / 长期没人动
      if (now - room.updatedAt > 20 * 60 * 1000) {
        this.rooms.delete(code);
        continue;
      }
      if (room.phase === 'lobby') {
        if (now - room.createdAt > 30 * 60 * 1000) {
          const missing = room.maxSeats - room.seats.length;
          room.close(`房间开了 30 分钟还没开始${missing > 0 ? `（还差 ${missing} 人）` : ''}`);
        }
        continue;
      }
      // 对局相关阶段：只要有人长时间不心跳，就是掉线
      const gone = room.seats.find((s) => !room.online(s));
      if (gone) {
        room.close(`${gone.name}掉线超过 25 秒`);
        continue;
      }
      room.expireMirrors(now);
      if (room.phase === 'preparing') {
        const round = room.rounds[room.currentRound];
        const since = round ? round.preparedAt : room.updatedAt;
        if (now - since > room.armTimeoutMs) {
          const missing = room.seats
            .filter((s) => !(round && round.armed.some((a) => a.seat === s.seat && a.ok)))
            .map((s) => s.name);
          room.close(`准备超时${missing.length ? '（' + missing.join('、') + '没能进曲库）' : ''}`);
        }
        continue;
      }
      if (room.phase === 'playing') {
        const round = room.rounds[room.currentRound];
        if (!round) continue;
        const deadline = (round.startAt || round.preparedAt || now) + 6 * 60 * 1000;
        if (now > deadline) room.close('这一首打了超过 6 分钟还没结算');
      }
      if (room.phase === 'settled') {
        const round = room.rounds[room.currentRound];
        if (round && round.result && now - round.result.settledAt > 5 * 60 * 1000) {
          room.close('结算后 5 分钟没有继续');
        }
      }
    }
  }

  summary() {
    return [...this.rooms.values()].filter((r) => !r.dan && !r.solo).map((r) => ({
      code: r.code,
      phase: r.phase,
      closeReason: r.closeReason || '',
      players: r.seats.map((s) => s.name),
      seats: r.seats.length,
      maxSeats: r.maxSeats,
      picks: r.playlist.length,
      totalRounds: r.totalRounds,
      mode: r.randomFilter ? `随机抽歌 · ${r.totalRounds} 首` : `${r.maxSeats}人×${r.picksPerPlayer}首`,
      rev: r.rev,
      createdAt: r.createdAt,
    }));
  }
}

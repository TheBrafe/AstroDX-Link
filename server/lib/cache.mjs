/**
 * AstroDX 成绩缓存解码 / 抽取
 *
 * 依据真实实现（Aya7d/astrodx_score_exporter）：
 *   1. AstroDX 2.2+ 默认：base64(AES-256-ECB/PKCS7)，密钥是静态字符串
 *   2. 旧版：raw deflate（C# DeflateStream）
 *   3. zlib / gzip
 *   4. 明文 JSON
 *
 * Windows/Android 上文件位置：.../files/cache
 */
import { createDecipheriv } from 'node:crypto';
import { inflateRawSync, inflateSync } from 'node:zlib';

const ASTRODX_AES_KEY = process.env.ADX_CACHE_KEY || '';
export const MAX_CACHE_BYTES = 32 * 1024 * 1024;

/** 64 位整数（谱面 hash）过 JSON.parse 会掉精度，先转字符串 */
function protectBigInts(text) {
  return text.replace(/"hash"\s*:\s*(-?\d{15,})/g, '"hash":"__BIGINT__$1__"');
}

function unprotect(value) {
  return typeof value === 'string' ? value.replace(/^__BIGINT__(-?\d+)__$/, '$1') : value;
}

export function decodeCache(input) {
  const buf = Buffer.isBuffer(input) ? input : Buffer.from(input);

  const tryJson = (text, format) => {
    const cleaned = text.replace(/^\uFEFF/, '').trim();
    if (!cleaned.startsWith('{') && !cleaned.startsWith('[')) return null;
    return { format, data: JSON.parse(protectBigInts(cleaned)) };
  };

  // 1) base64 文本 或 裸密文
  const asText = buf.toString('utf8');
  const candidates = [];
  const b64 = asText.replace(/^\uFEFF/, '').replace(/[^A-Za-z0-9+/=]/g, '');
  if (b64.length >= 32) candidates.push(Buffer.from(b64, 'base64'));
  if (buf.length >= 32 && buf.length % 16 === 0) candidates.push(buf);
  for (const cipherText of (ASTRODX_AES_KEY ? candidates : [])) {
    try {
      const decipher = createDecipheriv('aes-256-ecb', Buffer.from(ASTRODX_AES_KEY, 'utf8'), null);
      decipher.setAutoPadding(true);
      const plain = Buffer.concat([decipher.update(cipherText), decipher.final()]).toString('utf8');
      const parsed = tryJson(plain, 'encrypted');
      if (parsed) return parsed;
    } catch {
      /* 换下一种 */
    }
  }

  // 2) raw deflate
  try {
    const plain = inflateRawSync(buf, { maxOutputLength: MAX_CACHE_BYTES }).toString('utf8');
    const parsed = tryJson(plain, 'deflate');
    if (parsed) return parsed;
  } catch {
    /* 继续 */
  }

  // 3) zlib / gzip
  try {
    const plain = inflateSync(buf, { maxOutputLength: MAX_CACHE_BYTES }).toString('utf8');
    const parsed = tryJson(plain, 'zlib');
    if (parsed) return parsed;
  } catch {
    /* 继续 */
  }

  // 4) 明文
  const plainJson = tryJson(asText, 'json');
  if (plainJson) return plainJson;

  throw new Error('不是可识别的 AstroDX cache（已尝试 AES-256-ECB / deflate / zlib / json）');
}

// --- 记录抽取 --------------------------------------------------------------

const TITLE_KEYS = ['title', 'name', 'songname', 'song_name', 'musicname'];
const SCORE_KEYS = ['achievement', 'achievements', 'achievementrate', 'score', 'bestscore', 'scores', 'rate'];
const DX_KEYS = ['dxscore', 'deluxescore', 'dxScore'];

/** 达成率统一成 0..101 的百分数。缓存里可能是 0.995、99.5 或 995123(整数万分位) */
export function normalizeAchievement(raw) {
  let n = typeof raw === 'string' ? parseFloat(raw) : raw;
  if (typeof n !== 'number' || !Number.isFinite(n) || n <= 0) return 0;
  if (n > 1000) n = n / 10000;         // 1005123 -> 100.5123
  else if (n <= 1.01) n = n * 100;     // 0.995123 -> 99.5123
  if (n > 101) n = 101;
  return Math.round(n * 10000) / 10000;
}

const DIFF_BY_NAME = {
  basic: 'basic', bas: 'basic', easy: 'basic', white: 'basic',
  advanced: 'advanced', adv: 'advanced', green: 'advanced',
  expert: 'expert', exp: 'expert', yellow: 'expert',
  master: 'master', mas: 'master', red: 'master',
  remaster: 'remaster', 're:master': 'remaster', re_master: 'remaster',
  purple: 'remaster', utage: 'remaster', '宴': 'remaster', astral: 'remaster',
};

/** ADX 难度 id：1 Easy / 2 Basic / 3 Advanced / 4 Expert / 5 Master / 6+ Re:Master */
export function normalizeDifficulty(raw) {
  if (raw === null || raw === undefined) return null;
  const s = String(raw).toLowerCase().trim();
  if (DIFF_BY_NAME[s]) return DIFF_BY_NAME[s];
  if (s === '1' || s === '2' || s === '0') return 'basic';
  if (s === '3') return 'advanced';
  if (s === '4') return 'expert';
  if (s === '5') return 'master';
  if (s === '6' || s === '7' || s === '8') return 'remaster';
  return null;
}

/** 去掉谱师/曲包前缀与音轨编号，让同一个标题能对上 */
export function sanitizeTitle(raw) {
  if (!raw) return '';
  let t = String(raw).trim();
  try { t = t.normalize('NFKC'); } catch { /* 老 node */ }
  t = t.replace(/[\u201c\u201d]/g, '"').replace(/[\u2018\u2019]/g, "'");
  t = t.replace(/^\[(DX|STD|音|ST|宴|Utage|\d+\+?)\]\s*/i, '');
  t = t.replace(/\s*\[(dx|std|音|st|宴|utage)\]/gi, '');
  t = t.replace(/\s*\((dx|std|st|deluxe|standard)\)/gi, '');
  t = t.replace(/でらっくす譜面|でらっくす/g, '');
  t = t.replace(/^\d+[.\-_\s]+\s*/, '');
  return t.trim();
}

function lowerMap(node) {
  const map = new Map();
  for (const k of Object.keys(node)) map.set(k.toLowerCase(), k);
  return map;
}

/**
 * 深度遍历缓存，取出所有 achievement > 0 的谱面记录。
 * 缓存是「文件夹树 → 歌曲 → 难度 → 统计」的嵌套结构，字段名在不同版本里有出入，
 * 所以用键名匹配 + 上下文继承（标题/难度/类型）。
 */
export function extractRecords(data) {
  const out = [];

  const visit = (node, ctx, depth, path) => {
    if (depth > 14 || node === null || typeof node !== 'object') return;

    if (Array.isArray(node)) {
      node.forEach((item, i) => {
        const childCtx = { ...ctx };
        if (item && typeof item === 'object') {
          const id = item.id !== undefined ? item.id : null;
          if (id !== null) {
            const d = normalizeDifficulty(id);
            if (d) childCtx.difficulty = d;
          }
          const alias = item.alias || item.difficulty || item.diff;
          if (alias !== undefined) childCtx.difficulty = normalizeDifficulty(alias) || childCtx.difficulty;
        }
        visit(item, childCtx, depth + 1, `${path}[${i}]`);
      });
      return;
    }

    const low = lowerMap(node);
    const ctx2 = { ...ctx };

    for (const key of TITLE_KEYS) {
      const actual = low.get(key);
      if (actual && typeof node[actual] === 'string' && node[actual].trim()) {
        ctx2.title = node[actual].trim();
        break;
      }
    }
    for (const key of ['path', 'folder', 'directory']) {
      const actual = low.get(key);
      if (actual && typeof node[actual] === 'string' && node[actual].trim()) {
        ctx2.path = node[actual].trim();
        break;
      }
    }
    for (const key of ['alias', 'difficulty', 'diff', 'id', 'levelindex']) {
      const actual = low.get(key);
      if (actual !== undefined && node[actual] !== null && typeof node[actual] !== 'object') {
        const d = normalizeDifficulty(node[actual]);
        if (d) { ctx2.difficulty = d; break; }
      }
    }
    for (const key of ['level', 'value', 'diffvalue']) {
      const actual = low.get(key);
      if (actual !== undefined && typeof node[actual] !== 'object') {
        ctx2.level = String(node[actual]);
        break;
      }
    }

    // 分数节点
    let scoreKey = null;
    for (const key of SCORE_KEYS) {
      const actual = low.get(key);
      if (actual && (typeof node[actual] === 'number' || typeof node[actual] === 'string')) {
        const n = normalizeAchievement(node[actual]);
        if (n > 0) { scoreKey = actual; break; }
      }
    }

    const stats = node.stats && typeof node.stats === 'object' ? node.stats : null;
    if (!scoreKey && stats) {
      for (const key of SCORE_KEYS) {
        const actual = lowerMap(stats).get(key);
        if (actual && typeof stats[actual] === 'number') {
          const n = normalizeAchievement(stats[actual]);
          if (n > 0) { scoreKey = `stats.${actual}`; break; }
        }
      }
    }

    if (scoreKey) {
      const holder = scoreKey.startsWith('stats.')
        ? stats[scoreKey.slice(6)]
        : node[scoreKey];
      const achievement = normalizeAchievement(holder);
      if (achievement > 0) {
        let dxScore;
        for (const key of DX_KEYS) {
          const a = low.get(key.toLowerCase());
          if (a && typeof node[a] === 'number') { dxScore = node[a]; break; }
        }
        if (dxScore === undefined && stats) {
          const sm = lowerMap(stats);
          for (const key of DX_KEYS) {
            const a = sm.get(key.toLowerCase());
            if (a && typeof stats[a] === 'number') { dxScore = stats[a]; break; }
          }
        }
        const rawTitle = ctx2.title || basename(ctx2.path) || basename(path) || 'unknown';
        out.push({
          title: sanitizeTitle(rawTitle),
          rawTitle,
          difficulty: ctx2.difficulty || null,
          level: ctx2.level || null,
          achievement,
          dxScore: typeof dxScore === 'number' ? dxScore : undefined,
          hash: node.hash !== undefined ? unprotect(String(node.hash)) : undefined,
          path,
        });
      }
    }

    for (const [key, value] of Object.entries(node)) {
      if (value !== null && typeof value === 'object') {
        visit(value, ctx2, depth + 1, path ? `${path}.${key}` : key);
      }
    }
  };

  visit(data, { title: null, path: null, difficulty: null, level: null }, 0, '');
  return out;
}

function basename(p) {
  if (!p) return '';
  const parts = String(p).replace(/\\/g, '/').split('/').filter(Boolean);
  return parts.length ? parts[parts.length - 1] : '';
}

/**
 * 从缓存里挑出「本次这一轮」对应的记录。
 * 缓存只保存每个谱面的最好成绩，所以这里按标题(+难度)匹配，取达成率最高的那条。
 */
export function findRecord(data, wanted) {
  const records = extractRecords(data);
  const title = sanitizeTitle(wanted.title || '');
  const diff = normalizeDifficulty(wanted.difficulty);

  let pool = records.filter((r) => r.title === title);
  if (pool.length === 0) {
    // 退一步：包含匹配（曲名带后缀/前后缀差异）
    pool = records.filter((r) => r.title.includes(title) || title.includes(r.title));
  }
  if (pool.length === 0) return { record: null, reason: 'record_not_found', scanned: records.length };

  if (diff) {
    const exact = pool.filter((r) => r.difficulty === diff);
    if (exact.length) pool = exact;
  }

  pool.sort((a, b) => b.achievement - a.achievement);
  return { record: pool[0], reason: 'ok', scanned: records.length, candidates: pool.length };
}

/**
 * 曲库：扫描 charts/ 目录，识别「谱面包」并向客户端下发。
 *
 * 支持的源：
 *   charts/<版本>/<歌曲>/maidata.txt + track.mp3 ...   直接放文件夹
 *   charts/xxx.adx  /  charts/xxx.zip                   压缩包（随机访问，不解压）
 *
 * 压缩包不落地解压：只读中央目录建索引，玩家选到哪首就只读那首的几个文件。
 */
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, readdirSync, statSync, readFileSync } from 'node:fs';
import { basename, join, relative, sep } from 'node:path';
import { listFiles, zipEntries } from './zip.mjs';
import { ZipReader } from './zipfile.mjs';

const DIFF_NAMES = ['basic', 'advanced', 'expert', 'master', 'remaster'];
const DIFF_LABELS = ['Basic', 'Advanced', 'Expert', 'Master', 'Re:Master'];
const AUDIO_RE = /\.(mp3|ogg|wav|m4a|aac)$/i;

/**
 * ADX 的难度编号：2/1=Basic 3=Advanced 4=Expert 5=Master 6+=Re:Master。
 * 大多数谱面从 `lv_2` 起算（2=Basic），也有一批是从 `lv_1` 起算的 —— 交给 `base` 修正。
 */
const DIFF_BY_ID = { 2: 'basic', 3: 'advanced', 4: 'expert', 5: 'master', 6: 'remaster' };

/** 从 maidata.txt 取标题 / 艺术家 / 各难度等级（不做完整谱面解析，服务端不需要） */
export function parseMaidata(text) {
  const meta = { title: '', artist: '', levels: {}, marks: {} };
  const lines = [];
  for (const line of text.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed.startsWith('&')) continue;
    const eq = trimmed.indexOf('=');
    if (eq < 0) continue;
    lines.push([trimmed.slice(1, eq).trim().toLowerCase(), trimmed.slice(eq + 1).trim()]);
  }

  // 先看这份谱面是从 lv_1 还是 lv_2 开始编号的：1 起算的整张表要往前挪一位
  const ids = [];
  for (const [key] of lines) {
    if (/^lv_\d$/.test(key)) ids.push(Number(key.slice(3)));
    if (/^inote_\d$/.test(key)) ids.push(Number(key.slice(6)));
  }
  // Six-slot legacy packs start with Beginner, followed by Basic through Re:Master.
  const base = ids.includes(1) && !ids.includes(6) ? 1 : 2;
  meta.noteHashes = {};
  const source = text.replace(/^\uFEFF/, '').replace(/\r\n?/g, '\n').trim();
  const fields = [...source.matchAll(/^[ \t]*&([a-z0-9_]+)[ \t]*=/gim)];
  const seen = new Set();
  for (const [i, field] of fields.entries()) {
    const match = /^inote_(\d)$/i.exec(field[1]);
    if (!match) continue;
    const name = DIFF_NAMES[Number(match[1]) - base];
    if (!name) continue;
    if (seen.has(name)) { delete meta.noteHashes[name]; continue; }
    seen.add(name);
    let notes = source.slice(field.index + field[0].length, fields[i+1]?.index)
      .replace(/\|\|[^\n]*/g, '').replace(/[ \t\n]+/g, '');
    if (!notes.includes(',')) continue;
    if (!notes.startsWith('(')) notes = '(' + (source.match(/^[ \t]*&wholebpm[ \t]*=[ \t]*([0-9.]+)/im)?.[1] || '') + ')' + notes;
    meta.noteHashes[name] = chartContentHash(notes.replace(/\(([0-9]+)\.0+\)/g,'($1)'));
  }

  for (const [key, value] of lines) {
    if (key === 'title') meta.title = meta.title || value;
    else if (key === 'artist') meta.artist = meta.artist || value;
    else if (/^lv_\d$/.test(key)) {
      const name = DIFF_BY_ID[Number(key.slice(3)) - base + 2];
      if (name && meta.levels[name] == null) meta.levels[name] = value;
    } else if (/^inote_\d$/.test(key)) {
      const name = DIFF_BY_ID[Number(key.slice(6)) - base + 2];
      if (name) meta.marks[name] = true;
    }
  }

  meta.difficulties = DIFF_NAMES.map((name, index) => ({
    index,
    name,
    label: DIFF_LABELS[index],
    level: meta.levels[name] || null,
    present: Boolean(meta.marks[name]) || Boolean(meta.levels[name]),
    hasNotes: Boolean(meta.marks[name]),
  })).filter((diff) => diff.present);
  // New packs group Utage with each release, including two-player charts on slots 2/3.
  meta.utage = lines.some(([key, value]) => (key === 'genreid' && value === '107')
    || (key === 'genre' && value === '宴会場')) || (ids.includes(7) && !meta.difficulties.length);
  if (meta.utage && !meta.difficulties.length && ids.includes(7)) {
    const level = lines.find(([key]) => key === 'lv_7')?.[1] || null;
    // link.28 uses the remaster selection key for a single Utage slot.
    meta.difficulties.push({ index: 4, name: 'remaster', label: '宴谱', level,
      present: true, hasNotes: lines.some(([key]) => key === 'inote_7') });
  }
  delete meta.marks;
  return meta;
}

function listDirectoryFiles(dir) {
  return listFiles(dir);
}

function splitPath(name) {
  const index = name.lastIndexOf('/');
  return index < 0
    ? { dir: '', file: name }
    : { dir: name.slice(0, index), file: name.slice(index + 1) };
}

function makeId(rel, prefix) {
  return createHash('sha1').update(`${rel.toLowerCase()}#${prefix.toLowerCase()}`).digest('hex').slice(0, 12);
}

export function chartContentHash(text) {
  return createHash('sha256').update(text.replace(/^\uFEFF/, '').replace(/\r\n?/g, '\n').trim()).digest('hex');
}

class BufferCache {
  constructor(limit, entries) {
    this.limit = limit;
    this.maxEntries = entries;
    this.entries = new Map();
    this.size = 0;
  }

  clear() {
    this.entries.clear();
    this.size = 0;
  }

  get(key) {
    const entry = this.entries.get(key);
    if (!entry) return undefined;
    this.entries.delete(key);
    this.entries.set(key, entry);
    return entry.value;
  }

  set(key, value, bytes) {
    const previous = this.entries.get(key);
    if (previous) {
      this.size -= previous.bytes;
      this.entries.delete(key);
    }
    if (bytes > this.limit) return;
    while (this.size + bytes > this.limit || this.entries.size >= this.maxEntries) {
      const oldest = this.entries.keys().next().value;
      this.size -= this.entries.get(oldest).bytes;
      this.entries.delete(oldest);
    }
    this.entries.set(key, { value, bytes });
    this.size += bytes;
  }
}

export class Library {
  constructor(root, options = {}) {
    this.root = root;
    const index = join(root,'.pack-index.json');
    this.pack = existsSync(index) ? JSON.parse(readFileSync(index,'utf8')) : null;
    // pv.mp4 是 BGA 背景视频，动辄十几 MB，且完全不影响判定 —— 默认不下发，加速换谱
    this.includeVideo = Boolean(options.includeVideo);
    this.skipPattern = /(^|\/)(pv|bgm?video)\.(mp4|webm|mov)$/i;
    this.charts = new Map();
    this.publicIds = new Map();
    this.packageCache = new BufferCache(96 * 1024 * 1024, 64);
    this.coverCache = new BufferCache(24 * 1024 * 1024, 400);
    this.scannedAt = 0;
  }

  scan() {
    if (!existsSync(this.root)) mkdirSync(this.root, { recursive: true });
    this.charts.clear();
    this.publicIds.clear();
    this.packageCache.clear();
    this.coverCache.clear();

    const walk = (dir, depth = 0) => {
      if (depth > 3) return;
      let entries;
      try {
        entries = readdirSync(dir, { withFileTypes: true });
      } catch {
        return;
      }
      for (const entry of entries) {
        if (entry.name.startsWith('.')) continue;
        const full = join(dir, entry.name);
        if (entry.isDirectory()) {
          if (existsSync(join(full, 'maidata.txt'))) this.addFolder(full);
          else walk(full, depth + 1);
        } else if (/\.(adx|zip)$/i.test(entry.name)) {
          this.addArchive(full);
        }
      }
    };

    walk(this.root, 0);
    if (this.charts.size === 0 && existsSync(join(this.root, 'maidata.txt'))) this.addFolder(this.root);
    this.scannedAt = Date.now();
    return this.charts.size;
  }

  /** 普通文件夹形态：<dir>/maidata.txt */
  addFolder(dir) {
    const rel = relative(this.root, dir).split(sep).join('/') || basename(dir);
    const chartText = readFileSync(join(dir, 'maidata.txt'), 'utf8');
    const meta = parseMaidata(chartText);
    const files = readdirSync(dir);
    const audio = files.find((f) => AUDIO_RE.test(f)) || null;
    const id = makeId(rel, '');
    this.charts.set(id, {
      id,
      source: rel,
      utage: meta.utage || /utage/i.test(rel),
      dir,
      prefix: '',
      archive: null,
      stamp: statSync(join(dir, 'maidata.txt')).mtimeMs,
      title: meta.title || basename(dir),
      artist: meta.artist || '',
      contentHash: chartContentHash(chartText),
      noteHashes: meta.noteHashes, difficulties: meta.difficulties,
      audio,
      playable: Boolean(meta.title && audio),
      folder: `[ADXLINK]${id}`,
    });
  }

  /** 压缩包形态：一个包里可能有几百首，逐首登记 */
  addArchive(file) {
    let reader;
    try {
      reader = new ZipReader(file);
    } catch (error) {
      console.warn(`[library] 打不开 ${file}: ${error.message}`);
      return;
    }
    try {
      const rel = relative(this.root, file).split(sep).join('/') || basename(file);
      const byDir = new Map();
      for (const name of reader.list()) {
        if (name.endsWith('/')) continue;
        const { dir, file: fileName } = splitPath(name);
        let bucket = byDir.get(dir);
        if (!bucket) { bucket = new Map(); byDir.set(dir, bucket); }
        bucket.set(fileName.toLowerCase(), name);
      }

      for (const [prefix, files] of byDir) {
        const maidataEntry = files.get('maidata.txt');
        if (!maidataEntry) continue;
        let audio = null;
        for (const [lower, original] of files) {
          if (AUDIO_RE.test(lower)) { audio = original; break; }
        }
        let meta;
        let contentHash;
        try {
          const chartText = reader.readText(maidataEntry);
          meta = parseMaidata(chartText);
          contentHash = chartContentHash(chartText);
        } catch (error) {
          console.warn(`[library] 读 maidata 失败 ${prefix}: ${error.message}`);
          continue;
        }
        const rawId = makeId(rel, prefix);
        const id = this.pack?.aliases?.[rawId] || rawId;
        if (this.pack && this.charts.has(id)) throw new Error('Duplicate chart ID: '+id);
        if (!meta.title && this.pack?.titles?.[rawId]) meta.title = this.pack.titles[rawId];
        const utage = meta.utage || !!this.pack?.ratings?.[id]?.utage || /utage/i.test(basename(file));
        // Some clients treat a legacy ID as Utage even after a pack upgrade.
        // Use the new file ID for browsing only. Keep the stored score key stable.
        const publicId = !utage && this.pack?.useRawIds?.includes(id) ? rawId : id;
        if (publicId !== id) this.publicIds.set(publicId, id);
        this.charts.set(id, {
          id,
          publicId, utage,
          source: basename(file).replace(/\.(adx|zip)$/i, ''),
          dir: null,
          prefix,
          archive: file,
          stamp: statSync(file).mtimeMs,
          title: meta.title || basename(prefix),
          artist: meta.artist || '',
          contentHash,
          noteHashes: meta.noteHashes, difficulties: meta.difficulties,
          audio,
          playable: Boolean(meta.title && audio),
          folder: `[ADXLINK]${id}`,
        });
      }
    } finally {
      reader.close();
    }
  }

  list() {
    return [...this.charts.values()]
      .filter((chart) => chart.playable)
      .map((chart) => ({
        id: chart.publicId || chart.id,
        title: chart.title,
        artist: chart.artist,
        // Existing clients filter on "utage" in source, not a separate flag.
        source: chart.utage && !/utage/i.test(chart.source) ? chart.source + ' · UTAGE' : chart.source,
        utage: chart.utage,
        difficulties: chart.difficulties,
      }))
      .sort((a, b) => a.title.localeCompare(b.title, 'zh-Hans-CN'));
  }

  get(id) {
    return this.charts.get(this.publicIds.get(id) || id) || null;
  }

  /** 打包成 zip（条目为「谱面文件夹内的相对路径」），带缓存 */
  /** 曲绘：ADX 的谱面里叫 bg.jpg，也有用 jacket / cover 的 */
  coverOf(id) {
    const chart = this.get(id);
    if (!chart) return null;
    const key = `${chart.id}:${chart.stamp}`;
    const cached = this.coverCache.get(key);
    if (cached !== undefined) return cached;

    const pattern = /(^|\/)(bg|jacket|cover|illustration|sheet)\.(jpg|jpeg|png|webp)$/i;
    const rank = (name) => (/\bbg\./i.test(name) ? 0 : /jacket/i.test(name) ? 1 : 2);
    let buffer = null;
    try {
      if (chart.archive) {
        const reader = new ZipReader(chart.archive);
        try {
          const cut = chart.prefix.length + 1;
          const candidates = reader
            .list()
            .filter((name) => !name.endsWith('/') && name.startsWith(`${chart.prefix}/`))
            .filter((name) => pattern.test(name.slice(cut)))
            .sort((a, b) => rank(a.slice(cut)) - rank(b.slice(cut)) || a.length - b.length);
          if (candidates.length) buffer = reader.read(candidates[0]);
        } finally {
          reader.close();
        }
      } else {
        const files = listDirectoryFiles(chart.dir).filter((file) => pattern.test(basename(file)));
        files.sort((a, b) => rank(basename(a)) - rank(basename(b)));
        if (files.length) buffer = readFileSync(files[0]);
      }
    } catch (error) {
      buffer = null;
    }

    this.coverCache.set(key, buffer, buffer?.length ?? 0);
    return buffer;
  }

  packageOf(id) {
    const chart = this.get(id);
    if (!chart) return null;
    const cached = this.packageCache.get(id);
    if (cached && cached.stamp === chart.stamp) return cached.buffer;

    let buffer;
    if (chart.archive) {
      const reader = new ZipReader(chart.archive);
      try {
        const cut = chart.prefix.length + 1;
        const entries = [];
        for (const name of reader.list()) {
          if (name.endsWith('/')) continue;
          if (!name.startsWith(`${chart.prefix}/`)) continue;
          const relative = name.slice(cut);
          if (!this.includeVideo && this.skipPattern.test(relative)) continue;
          entries.push({ name: relative, data: reader.read(name) });
        }
        buffer = zipEntries(entries);
      } finally {
        reader.close();
      }
    } else {
      const entries = [];
      for (const file of listDirectoryFiles(chart.dir)) {
        const relative = file.slice(chart.dir.length + 1).split(sep).join('/');
        if (!this.includeVideo && this.skipPattern.test(relative)) continue;
        entries.push({ name: relative, data: readFileSync(file) });
      }
      buffer = zipEntries(entries);
    }

    this.packageCache.set(id, { stamp: chart.stamp, buffer }, buffer.length);
    return buffer;
  }
}

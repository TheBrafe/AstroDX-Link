import { readFileSync, writeFileSync, renameSync } from 'node:fs';
import { join } from 'node:path';
import { Worker, isMainThread, workerData, parentPort } from 'node:worker_threads';

const names = ['basic','advanced','expert','master','remaster'];
const keys = ['bas','adv','exp','mas','remas'];
const sources = {
  fish: ['https://www.diving-fish.com/api/maimaidxprober/music_data'],
  lxns: ['https://maimai.lxns.net/api/v0/maimai/song/list?all=true'],
  jp: ['https://dp4p6x0xfi5o9.cloudfront.net/maimai/data.json'],
};
for (const key of ['music-ex','music-ex-deleted']) {
  sources[key] = ['https://cdn.jsdelivr.net/gh/zvuc/otoge-db@main/', 'https://raw.githubusercontent.com/zvuc/otoge-db/main/']
    .map(base => base + 'maimai/data/' + key + '.json');
}
const norm = s => String(s ?? '').normalize('NFKC').toLowerCase().replace(/\s+/g,'');
const title = s => norm(s).replace(/^\[(?:sd|dx)\]|\[(?:sd|dx)\]$/g,'');
const valid = (v, level) => Number.isFinite(v) && v >= 1 && v <= 15 && Number.isInteger(v*10)
  && Math.floor(v) === parseInt(level,10) && (!level.endsWith('+') || (v*10)%10 >= 6);

// Only indexed pack files are eligible. The numeric prefix distinguishes SD and DX.
export function targets(library, metadata) {
  const result = [];
  for (const [id, row] of Object.entries(library.pack?.ratings || {})) {
    const chart = library.get(id);
    if (!chart?.playable || chart.community || chart.utage || row.utage || metadata[id]?.utage) continue;
    const number = Number(chart.prefix?.split('/').at(-1).match(/^(\d+)\s/)?.[1]);
    if (!number || number >= 20000 || !chart.artist || !chart.contentHash) continue;
    for (const diff of chart.difficulties) {
      if (!names.includes(diff.name) || !diff.hasNotes || !/^\d{1,2}\+?$/.test(diff.level)
        || Number.isFinite(row[diff.name]) || Number.isFinite(metadata[id]?.[diff.name])) continue;
      result.push({ id, hash:chart.contentHash, number, dx:number>=10000, title:title(chart.title),
        artist:norm(chart.artist), difficulty:diff.name, level:diff.level });
    }
  }
  return result;
}

// Do not substitute levelValue or internalLevelValue: some catalogs default them to the display level.
export function lookup(key, data, queries) {
  const songs = key==='lxns' || key==='jp' ? data?.songs : data;
  if (!Array.isArray(songs) || !songs.length) throw Error('empty catalog');
  const byTitle = new Map();
  for (const song of songs) {
    const k = title(song.title);
    if (!byTitle.has(k)) byTitle.set(k,[]);
    byTitle.get(k).push(song);
  }
  return queries.map(q=>{
    const i = names.indexOf(q.difficulty);
    const options = [];
    function offer(level, value) {
      if (String(level) !== q.level) return;
      const v = typeof value==='string' && /^\d{1,2}\.\d$/.test(value) ? Number(value) : value;
      if (valid(v,q.level)) options.push(v);
    }
    for (const song of byTitle.get(q.title) || []) {
      if (norm(key==='fish' ? song.basic_info?.artist : song.artist) !== q.artist) continue;
      if (key==='fish') {
        if (Number(song.id)===q.number && song.type===(q.dx?'DX':'SD')) offer(song.level?.[i],song.ds?.[i]);
      } else if (key==='lxns') {
        if (Number(song.id)!==q.number%10000) continue;
        const type = q.dx?'dx':'standard';
        for (const d of song.difficulties?.[type] || [])
          if (d.type===type && d.difficulty===i) offer(d.level,d.level_value);
      } else if (key==='jp') {
        for (const d of song.sheets || [])
          if (!d.isSpecial && d.type===(q.dx?'dx':'std') && d.difficulty===q.difficulty) offer(d.level,d.internalLevel);
      } else {
        const field = (q.dx?'dx_lev_':'lev_') + keys[i];
        offer(song[field],song[field+'_i']);
      }
    }
    return options.length===1 ? options[0] : null;
  });
}

export function resolveRatings(queries, matches) {
  const rows = [];
  for (const [i,q] of queries.entries()) {
    const found = Object.keys(matches).filter(k=>valid(matches[k][i],q.level));
    const values = new Set(found.map(k=>matches[k][i]));
    if (values.size !== 1) continue; // different versions disagree
    rows.push({id:q.id,hash:q.hash,difficulty:q.difficulty,value:matches[found[0]][i],sources:found});
  }
  return rows;
}

async function download(url) {
  const response = await fetch(url,{ signal:AbortSignal.timeout(45000), redirect:'error' });
  if (!response.ok) throw Error('HTTP '+response.status);
  const chunks = [];
  let size = 0;
  for await (const chunk of response.body) {
    size += chunk.length;
    if (size>16*1024*1024) throw Error('catalog too large');
    chunks.push(chunk);
  }
  return JSON.parse(Buffer.concat(chunks).toString('utf8'));
}

export async function collect(queries, read=download) {
  const matches = {}, failed = [];
  for (const [key,urls] of Object.entries(sources)) {
    for (const url of urls) {
      try { matches[key]=lookup(key,await read(url,key),queries); break; }
      catch { /* try the alternate mirror */ }
    }
    if (!matches[key]) failed.push(key);
  }
  return { rows:resolveRatings(queries,matches), failed };
}

if (!isMainThread && workerData?.job==='rating-sync') {
  parentPort.postMessage(await collect(workerData.queries));
}

export function applyRatings(library, metadata, rows) {
  const todo = targets(library,metadata);
  const wanted = new Map(todo.map(q=>[q.id+':'+q.difficulty,q]));
  for (const row of rows) {
    const k = row?.id+':'+row?.difficulty;
    const q = wanted.get(k);
    if (!q || row.hash!==q.hash || !valid(row.value,q.level) || !Array.isArray(row.sources)
      || !row.sources.length || !row.sources.every(s=>Object.hasOwn(sources,s))) continue;
    (metadata[q.id] ??= {})[q.difficulty]=row.value;
    wanted.delete(k);
  }
  return todo.length-wanted.size;
}

function cached(file) {
  try {
    const rows = JSON.parse(readFileSync(file,'utf8'));
    if (Array.isArray(rows)) return rows;
  } catch (e) { if (e.code!=='ENOENT') console.warn('[ratings] invalid cache',e.message); }
  return [];
}

export function startRatings(library, social, dataDir) {
  if (!library.pack?.ratings) return;
  const file = join(dataDir,'auto-ratings.json');
  const restore = () => {
    const count = applyRatings(library,social.metadata,cached(join(library.root,'.auto-ratings.json')))
      + applyRatings(library,social.metadata,cached(file));
    console.log('[ratings] restored',count);
  };
  restore();
  if (process.env.ADX_RATING_SYNC==='off') return;
  function refresh() {
    const queries = targets(library,social.metadata);
    if (!queries.length) return;
    // Fetch and parse public catalogs outside the room/event loop. No local data goes into HTTP requests.
    const worker = new Worker(new URL(import.meta.url),{
      workerData:{job:'rating-sync',queries},resourceLimits:{maxOldGenerationSizeMb:96}
    });
    worker.on('error', e=>console.warn('[ratings] refresh failed',e.message));
    worker.once('message',({rows,failed})=>{
      console.log('[ratings] found',rows.length,'of',queries.length,'unavailable',failed.join(','));
      if (!rows.length) return;
      try {
        const next = new Map();
        for (const r of [...cached(file),...rows]) if (r && library.get(r.id)?.contentHash===r.hash)
          next.set(r.id+':'+r.difficulty,r);
        writeFileSync(file+'.tmp',JSON.stringify([...next.values()]),{mode:0o600});
        renameSync(file+'.tmp',file);
        applyRatings(library,social.metadata,rows);
      } catch(e) { console.warn('[ratings] cache write failed',e.message); }
    });
    worker.unref();
  }
  setTimeout(refresh,10000).unref();
  setInterval(refresh,86400000).unref();
}

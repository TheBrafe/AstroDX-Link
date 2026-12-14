import { randomInt } from 'node:crypto';

const difficulties = new Set(['basic', 'advanced', 'expert', 'master', 'remaster']);

export function randomFilter(input) {
  const difficulty = input?.difficulty ?? '';
  const min = input?.min ?? null;
  const max = input?.max ?? null;
  const valid = (n) => n === null || (typeof n === 'number' && n >= 1 && n <= 15
    && Math.abs(n * 10 - Math.round(n * 10)) < 1e-8);
  if ((difficulty !== '' && !difficulties.has(difficulty)) || !valid(min) || !valid(max)
      || (min !== null && max !== null && min > max)) return null;
  return { difficulty, min, max };
}

export function randomPool(charts, metadata, filter) {
  const songs = new Map();
  for (const chart of charts) {
    const meta = metadata[chart.id];
    if (!chart.playable || meta?.utage) continue;
    const matches = chart.difficulties.filter((diff) => {
      if (!diff.present || diff.hasNotes === false || (filter.difficulty && diff.name !== filter.difficulty)) return false;
      if (filter.min === null && filter.max === null) return true;
      const level = String(diff.level ?? '').normalize('NFKC').trim();
      const constant = meta?.[diff.name] ?? (/^\d+\.\d$/.test(level) ? Number(level) : null);
      if (Number.isFinite(constant)) return constant >= (filter.min ?? 1) && constant <= (filter.max ?? 15);
      return false;
    });
    if (matches.length === 0) continue;
    const key = chart.title.normalize('NFKC').trim().toLowerCase();
    if (!songs.has(key)) songs.set(key, []);
    songs.get(key).push(...matches.map((diff) => ({
      chartId: chart.id, title: chart.title, artist: chart.artist, difficulty: diff.name,
    })));
  }
  return [...songs.values()];
}

export function drawSongs(pool, count) {
  const remaining = pool.slice();
  return Array.from({ length: count }, (_, index) => {
    const picked = randomInt(index, remaining.length);
    [remaining[index], remaining[picked]] = [remaining[picked], remaining[index]];
    const candidates = remaining[index];
    return { index, by: null, ...candidates[randomInt(candidates.length)] };
  });
}

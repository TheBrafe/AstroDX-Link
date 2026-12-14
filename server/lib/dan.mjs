import { readFileSync } from 'node:fs';
export const DAN_SONGS = 4;
const courses = JSON.parse(readFileSync(new URL('./dan-courses.json', import.meta.url), 'utf8'));
const tiers = new Map(courses.map(course => [course.id, course]));
export function danById(id) {
  return tiers.has(id) ? { ...tiers.get(id) } : null;
}

export function danJudgements(payload) {
  const { great, good, miss } = payload;
  return [great, good, miss].every((n) => Number.isSafeInteger(n) && n >= 0 && n <= 100000)
    ? { great, good, miss } : null;
}

export function settleDan(run, counts) {
  const before = run.remaining;
  const lost = counts.great * run.great + counts.good * run.good + counts.miss * run.miss;
  const afterDamage = Math.max(0, before - lost);
  run.failed ||= afterDamage === 0;
  run.remaining = run.failed ? 0 : Math.min(run.life, afterDamage + run.heal);
  run.played += 1;
  return { ...counts, before, lost, healed: run.remaining - afterDamage, remaining: run.remaining, failed: run.failed };
}

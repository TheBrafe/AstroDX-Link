const grades = [
  [100.5, 22.4], [100, 21.6], [99.5, 21.1], [99, 20.8], [98, 20.3],
  [97, 20], [94, 16.8], [90, 15.2], [80, 13.6], [75, 12],
  [70, 11.2], [60, 9.6], [50, 8], [40, 6.4], [30, 4.8], [20, 3.2], [10, 1.6], [0, 0],
];

export function chartRating(constant, achievement) {
  const [, coefficient] = grades.find(([threshold]) => achievement >= threshold) || [0, 0];
  const amount = Math.min(1005000, Math.round(achievement * 10000));
  return Math.floor(Math.round(constant * 10) * amount * Math.round(coefficient * 10) / 100000000);
}

export function bestRating(scores) {
  const best = new Map();
  for (const row of scores) {
    if (!Number.isFinite(row.constant)) continue;
    const key = `${row.chart_id}:${row.difficulty}`;
    const rating = chartRating(row.constant, row.achievement);
    if (rating > (best.get(key)?.rating ?? -1)) best.set(key, { ...row, rating });
  }
  const sorted = [...best.values()].sort((a, b) => b.rating - a.rating || b.achievement - a.achievement);
  const charts = sorted.slice(0, 50);
  return { total: charts.reduce((sum, row) => sum + row.rating, 0), charts };
}

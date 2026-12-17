// Create a fresh index from an operator-owned catalog. Never replace existing ID mappings.
import { statSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { Library } from '../server/lib/library.mjs';

const root = process.argv[2];
if (!root || !statSync(root).isDirectory()) throw Error('Usage: node tools/index-pack.mjs CHARTS');
const library = new Library(root);
if (library.pack) throw Error('An index already exists. Use a separate directory for a new pack.');
if (!library.scan()) throw Error('No charts found');
const ratings = {};
for (const c of library.charts.values()) {
  if (!c.playable || c.community) continue;
  const row = ratings[c.id] = {};
  if (c.utage) { row.utage=true; continue; }
  for (const d of c.difficulties) {
    if (d.hasNotes && /^\d{1,2}\.\d$/.test(d.level) && Number(d.level)>0 && Number(d.level)<=15)
      row[d.name]=Number(d.level);
  }
}
if (!Object.keys(ratings).length) throw Error('No playable charts');
writeFileSync(join(root,'.pack-index.json'),JSON.stringify({aliases:{},ratings})+'\n',{flag:'wx'});
console.log('Indexed',Object.keys(ratings).length,'charts');

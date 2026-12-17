// Usage: node link.28/tools/resolve-ratings.mjs charts-1217 [local-reference-directory]
import { readFileSync, writeFileSync, renameSync } from 'node:fs';
import { join } from 'node:path';
import { Library } from '../server/lib/library.mjs';
import { targets, collect, applyRatings } from '../server/lib/auto-ratings.mjs';
const [root,refs] = process.argv.slice(2);
const lib = new Library(root);
lib.scan();
if (!lib.pack?.ratings) throw Error('Missing pack index');
const file = join(root,'.auto-ratings.json');
const metadata = structuredClone(lib.pack.ratings);
let existing=[];
try { existing=JSON.parse(readFileSync(file,'utf8')); }
catch(e) { if(e.code!=='ENOENT') throw e; }
applyRatings(lib,metadata,existing);
const queries = targets(lib,metadata);
const {rows,failed} = await collect(queries,refs ? async (_,key)=>JSON.parse(readFileSync(join(refs,key+'.json'),'utf8')) : undefined);
if(failed.length) console.warn('Unavailable:',failed);
if(rows.length) {
  const next = new Map();
  for(const r of [...existing,...rows]) if (lib.get(r.id)?.contentHash===r.hash) next.set(r.id+':'+r.difficulty,r);
  writeFileSync(file+'.tmp',JSON.stringify([...next.values()],null,2)+'\n');
  renameSync(file+'.tmp',file);
}
console.log({missing:queries.length,filled:applyRatings(lib,metadata,rows),remaining:targets(lib,metadata).length});

import { createHash } from 'node:crypto';
import { createReadStream, mkdirSync, statSync, statfsSync, writeFileSync, unlinkSync } from 'node:fs';
import { join } from 'node:path';
import { parseMaidata, chartContentHash } from './library.mjs';
import { SocialError } from './social.mjs';

const MB=1024*1024;
function check(ok,message,status=400) { if(!ok) throw new SocialError(status,message); }

// ADX1, two format bytes, big-endian chart/audio lengths, chart, audio, optional cover.
// Never accept filenames, paths or compressed data supplied by an uploader.
export function inspect(raw) {
  check(raw.length>14 && raw.toString('latin1',0,4)==='ADX1','无效的自制谱文件');
  const a=raw[4], c=raw[5], n=raw.readUInt32BE(6), m=raw.readUInt32BE(10);
  check(n>0 && n<=2*MB && m>=12 && n+m+14<=raw.length,'文件长度错误');
  const music=raw.subarray(14+n,14+n+m), cover=raw.subarray(14+n+m);
  const head=music.toString('latin1',0,12);
  check([false,head.startsWith('ID3') || (music[0]===255 && (music[1]&224)===224),
    head.startsWith('OggS'),head.startsWith('RIFF') && head.endsWith('WAVE'),head.slice(4,8)==='ftyp'][a],'音频格式错误');
  check(cover.length<=5*MB && [cover.length===0,cover[0]===255 && cover[1]===216 && cover[2]===255,
    cover.subarray(0,8).equals(Buffer.from('89504e470d0a1a0a','hex'))][c],'封面格式错误或超过 5 MB');
  let text;
  try { text=new TextDecoder('utf-8',{fatal:true}).decode(raw.subarray(14,14+n)); }
  catch { throw new SocialError(400,'请使用 UTF-8 编码'); }
  text=text.replace(/^\uFEFF/, '').replace(/\r\n?/g,'\n');
  check(!text.includes('\0') && /^&inote_[1-7][ \t]*=[ \t\r\n]*[^&\s]/im.test(text),'未找到有效音符');
  const meta=parseMaidata(text);
  check(meta.title && meta.title.length<=120 && meta.artist.length<=120,'请填写曲名，曲名和艺术家最多 120 字');
  const levels=meta.difficulties.filter(d=>d.hasNotes).map(d=>d.label+' '+(d.level||'?').slice(0,10)).join(' · ');
  check(levels,'未找到支持的难度');
  return {id:chartContentHash(text),title:meta.title,artist:meta.artist,levels};
}

export class Community {
  constructor(data,db,library) {
    this.dir=join(data,'community');
    mkdirSync(this.dir,{recursive:true});
    this.db=db;
    this.library=library;
    this.active=new Set();
    db.exec('CREATE TABLE IF NOT EXISTS community_charts (id TEXT PRIMARY KEY, title TEXT, artist TEXT, levels TEXT, owner TEXT, created INTEGER, size INTEGER, sha256 TEXT)');
  }
  list(params) {
    const offset=Math.max(0,Math.min(100000,parseInt(params.get('offset'),10)||0));
    const q=(params.get('q')||'').trim().slice(0,80);
    const rows=this.db.prepare('SELECT c.id,c.title,c.artist,c.levels,a.name AS uploader,c.created,c.size,c.sha256 FROM community_charts c JOIN accounts a ON a.handle=c.owner WHERE instr(lower(c.title||char(10)||c.artist||char(10)||a.name),lower(?))>0 ORDER BY c.created DESC,c.id LIMIT 31 OFFSET ?').all(q,offset);
    return {charts:rows.slice(0,30),next:rows.length>30?offset+30:null};
  }
  async upload(req,user) {
    const size=Number(req.headers['content-length']);
    check(Number.isSafeInteger(size) && size>0 && size<=48*MB,'单首上限 48 MB',413);
    check(!this.active.has(user.handle) && this.active.size<3,'正在上传，请稍后再试',429);
    const quota=this.db.prepare('SELECT count(*) AS n FROM community_charts WHERE owner=? AND created>?').get(user.handle,Date.now()-86400000);
    check(quota.n<10,'每个账号 24 小时内最多上传 10 首',429);
    this.active.add(user.handle);
    try {
      const raw=Buffer.allocUnsafe(size);
      let pos=0;
      for await(const chunk of req) {
        check(pos+chunk.length<=size,'文件长度错误');
        chunk.copy(raw,pos);pos+=chunk.length;
      }
      check(pos===size,'上传未完成');
      const {id,title,artist,levels}=inspect(raw);
      check(![...this.library.charts.values()].some(c=>c.contentHash===id),'该谱面已在常规曲库',409);
      check(!this.db.prepare('SELECT 1 FROM community_charts WHERE id=?').get(id),'这首自制谱已发布',409);
      const disk=statfsSync(this.dir);
      check(disk.bavail*disk.bsize>size+512*MB,'服务器空间不足',507);
      const file=join(this.dir,id);
      const sha=createHash('sha256').update(raw).digest('hex');
      writeFileSync(file,raw,{flag:'wx',mode:0o600});
      try {
        this.db.prepare('INSERT INTO community_charts VALUES (?,?,?,?,?,?,?,?)').run(id,title,artist,levels,user.handle,Date.now(),size,sha);
      } catch(e){unlinkSync(file);throw e;}
      return {id,title};
    } finally {this.active.delete(user.handle);}
  }
  download(id,res) {
    const row=this.db.prepare('SELECT size FROM community_charts WHERE id=?').get(id);
    check(row,'自制谱不存在',404);
    const path=join(this.dir,id);
    check(statSync(path).size===row.size,'自制谱文件损坏',500);
    res.writeHead(200,{'Content-Type':'application/octet-stream','Content-Length':row.size,'X-Content-Type-Options':'nosniff'});
    createReadStream(path).on('error',()=>res.destroy()).pipe(res);
  }
}

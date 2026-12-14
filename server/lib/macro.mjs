/**
 * 自动开局脚本（宏）+ 截图存档
 *
 * 为什么用宏而不是直接调游戏内部函数：ADX 是 Unity IL2CPP 编译产物，
 * 想「打开指定谱面」必须注入 native 层去调它的 StartGame 协程，
 * 参数与实例都要在真机上反复试；宏是在系统层点屏幕，不碰游戏代码，
 * 坐标可以服务端随时改，不用重新打包 APK。
 *
 * 宏格式：
 * {
 *   "enabled": true,
 *   "leadMs": 4500,              // 拉起游戏后等多久开始执行
 *   "steps": [
 *     { "wait": 300, "shot": true, "label": "hub" },
 *     { "wait": 800, "tap": [0.5, 0.72] }
 *   ]
 * }
 * tap 用 0~1 的归一化坐标（x/宽, y/高），换分辨率也不用改。
 */
import { existsSync, mkdirSync, readFileSync, writeFileSync, readdirSync, statSync, unlinkSync } from 'node:fs';
import { join } from 'node:path';

export const DEFAULT_MACRO = {
  enabled: true,
  leadMs: 4500,
  // 默认只截一张图：第一次跑就能看到 ADX 主界面长什么样，
  // 拿到图再决定点哪儿，不用盲猜坐标。
  steps: [{ wait: 200, shot: true, label: 'hub' }],
};

export class MacroStore {
  constructor(dataDir) {
    this.dir = join(dataDir, 'macro.json');
    this.shotDir = join(dataDir, 'shots');
    mkdirSync(this.shotDir, { recursive: true });
    this.current = this.load();
  }

  load() {
    try {
      if (!existsSync(this.dir)) return { ...DEFAULT_MACRO };
      const data = JSON.parse(readFileSync(this.dir, 'utf8'));
      return this.sanitize(data);
    } catch {
      return { ...DEFAULT_MACRO };
    }
  }

  sanitize(raw) {
    const out = { ...DEFAULT_MACRO };
    if (!raw || typeof raw !== 'object') return out;
    if (typeof raw.enabled === 'boolean') out.enabled = raw.enabled;
    if (Number.isFinite(raw.leadMs)) out.leadMs = Math.min(Math.max(raw.leadMs, 0), 60000);
    if (Array.isArray(raw.steps)) {
      out.steps = raw.steps.slice(0, 30).map((step) => {
        const item = {};
        const wait = Number(step && step.wait);
        item.wait = Number.isFinite(wait) ? Math.min(Math.max(wait, 0), 60000) : 500;
        if (step && Array.isArray(step.tap) && step.tap.length === 2) {
          const x = Number(step.tap[0]);
          const y = Number(step.tap[1]);
          if (Number.isFinite(x) && Number.isFinite(y)) {
            item.tap = [Math.min(Math.max(x, 0), 1), Math.min(Math.max(y, 0), 1)];
          }
        }
        if (step && step.shot) item.shot = true;
        if (step && typeof step.label === 'string') item.label = step.label.slice(0, 32);
        return item;
      });
      if (!out.steps.length) out.steps = [{ wait: 200, shot: true, label: 'hub' }];
    }
    return out;
  }

  save(raw) {
    this.current = this.sanitize(raw);
    writeFileSync(this.dir, JSON.stringify(this.current, null, 2));
    return this.current;
  }

  /** 客户端传上来的是 dataURL 或纯 base64 的 png/jpeg */
  saveShot(room, label, base64) {
    const clean = String(base64 || '').replace(/^data:image\/[a-z]+;base64,/i, '');
    if (!clean) throw new Error('empty_image');
    const buffer = Buffer.from(clean, 'base64');
    if (!buffer.length) throw new Error('empty_image');
    if (buffer.length > 6 * 1024 * 1024) throw new Error('image_too_large');
    const safeRoom = String(room || 'noroom').replace(/[^A-Za-z0-9_-]/g, '').slice(0, 12) || 'noroom';
    const safeLabel = String(label || 'shot').replace(/[^A-Za-z0-9_-]/g, '').slice(0, 24) || 'shot';
    const stamp = new Date();
    const pad = (n) => String(n).padStart(2, '0');
    const name = `${safeRoom}-${pad(stamp.getMonth() + 1)}${pad(stamp.getDate())}-${pad(stamp.getHours())}${pad(stamp.getMinutes())}${pad(stamp.getSeconds())}-${safeLabel}-${Math.random().toString(36).slice(2, 6)}.png`;
    writeFileSync(join(this.shotDir, name), buffer);
    this.prune();
    return name;
  }

  /** 只留最近 40 张，别把磁盘塞满 */
  prune() {
    try {
      const files = readdirSync(this.shotDir)
        .map((name) => ({ name, at: statSync(join(this.shotDir, name)).mtimeMs }))
        .sort((a, b) => b.at - a.at);
      for (const file of files.slice(40)) {
        try { unlinkSync(join(this.shotDir, file.name)); } catch { /* 忽略 */ }
      }
    } catch { /* 忽略 */ }
  }

  listShots(limit = 12) {
    try {
      return readdirSync(this.shotDir)
        .filter((name) => name.endsWith('.png'))
        .map((name) => ({ name, at: statSync(join(this.shotDir, name)).mtimeMs }))
        .sort((a, b) => b.at - a.at)
        .slice(0, limit);
    } catch {
      return [];
    }
  }

  /** 客户端把原生层导出的结构/日志传上来，方便后续校准 */
  saveLog(room, name, text) {
    const body = String(text || '');
    if (!body) throw new Error('empty_log');
    if (body.length > 4 * 1024 * 1024) throw new Error('log_too_large');
    const dir = join(this.shotDir, '..', 'logs');
    mkdirSync(dir, { recursive: true });
    const safeRoom = String(room || 'noroom').replace(/[^A-Za-z0-9_-]/g, '').slice(0, 12) || 'noroom';
    const safeName = String(name || 'log').replace(/[^A-Za-z0-9_.-]/g, '').slice(0, 40) || 'log';
    const stamp = new Date();
    const pad = (n) => String(n).padStart(2, '0');
    const file = `${safeRoom}-${pad(stamp.getMonth() + 1)}${pad(stamp.getDate())}-${pad(stamp.getHours())}${pad(stamp.getMinutes())}${pad(stamp.getSeconds())}-${safeName}`;
    writeFileSync(join(dir, file), body, 'utf8');
    return file;
  }

  shotPath(name) {
    const safe = String(name || '').replace(/[^A-Za-z0-9_.-]/g, '');
    if (!safe.endsWith('.png')) return null;
    const file = join(this.shotDir, safe);
    return existsSync(file) ? file : null;
  }
}

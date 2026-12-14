/**
 * 随机访问 zip 读取器（只读中央目录 + 按需读单个条目）
 *
 * 为什么不用整包读进内存：这个曲库是 27 个 1.3GB 的版本包，
 * 全解压要 16GB+，整包读内存更不可能。这里只读索引，需要哪个文件读哪个。
 */
import { closeSync, fstatSync, openSync, readSync } from 'node:fs';
import { inflateRawSync } from 'node:zlib';

const EOCD_SIG = 0x06054b50;
const EOCD64_SIG = 0x06064b50;
const EOCD64_LOCATOR_SIG = 0x07064b50;
const CEN_SIG = 0x02014b50;

export class ZipReader {
  constructor(path) {
    this.path = path;
    this.fd = openSync(path, 'r');
    this.size = fstatSync(this.fd).size;
    this.entries = new Map();
    this.#readCentralDirectory();
  }

  #readAt(offset, length) {
    if (length <= 0) return Buffer.alloc(0);
    const buffer = Buffer.alloc(length);
    let read = 0;
    while (read < length) {
      const got = readSync(this.fd, buffer, read, length - read, offset + read);
      if (got <= 0) break;
      read += got;
    }
    return read === length ? buffer : buffer.subarray(0, read);
  }

  #readCentralDirectory() {
    const tailLength = Math.min(this.size, 66 * 1024);
    const tail = this.#readAt(this.size - tailLength, tailLength);

    let eocd = -1;
    for (let i = tail.length - 22; i >= 0; i--) {
      if (tail.readUInt32LE(i) === EOCD_SIG) { eocd = i; break; }
    }
    if (eocd < 0) throw new Error(`zip: 找不到 EOCD（${this.path}）`);

    let count = tail.readUInt16LE(eocd + 10);
    let cdSize = tail.readUInt32LE(eocd + 12);
    let cdOffset = tail.readUInt32LE(eocd + 16);

    // zip64
    if (cdOffset === 0xffffffff || cdSize === 0xffffffff || count === 0xffff) {
      const locatorOffset = this.size - tailLength + eocd - 20;
      if (locatorOffset >= 0) {
        const locator = this.#readAt(locatorOffset, 20);
        if (locator.length === 20 && locator.readUInt32LE(0) === EOCD64_LOCATOR_SIG) {
          const eocd64Offset = Number(locator.readBigUInt64LE(8));
          const header = this.#readAt(eocd64Offset, 56);
          if (header.readUInt32LE(0) === EOCD64_SIG) {
            count = Number(header.readBigUInt64LE(32));
            cdSize = Number(header.readBigUInt64LE(40));
            cdOffset = Number(header.readBigUInt64LE(48));
          }
        }
      }
    }

    const cd = this.#readAt(cdOffset, cdSize);
    let pointer = 0;
    for (let i = 0; i < count; i++) {
      if (pointer + 46 > cd.length || cd.readUInt32LE(pointer) !== CEN_SIG) break;
      const flags = cd.readUInt16LE(pointer + 8);
      const method = cd.readUInt16LE(pointer + 10);
      let compSize = cd.readUInt32LE(pointer + 20);
      let uncompSize = cd.readUInt32LE(pointer + 24);
      const nameLen = cd.readUInt16LE(pointer + 28);
      const extraLen = cd.readUInt16LE(pointer + 30);
      const commentLen = cd.readUInt16LE(pointer + 32);
      let localOffset = cd.readUInt32LE(pointer + 42);
      const name = cd.toString(flags & 0x800 ? 'utf8' : 'latin1', pointer + 46, pointer + 46 + nameLen);

      // zip64 扩展字段
      if (compSize === 0xffffffff || uncompSize === 0xffffffff || localOffset === 0xffffffff) {
        let extra = pointer + 46 + nameLen;
        const end = extra + extraLen;
        while (extra + 4 <= end) {
          const id = cd.readUInt16LE(extra);
          const size = cd.readUInt16LE(extra + 2);
          if (id === 0x0001) {
            let cursor = extra + 4;
            if (uncompSize === 0xffffffff) { uncompSize = Number(cd.readBigUInt64LE(cursor)); cursor += 8; }
            if (compSize === 0xffffffff) { compSize = Number(cd.readBigUInt64LE(cursor)); cursor += 8; }
            if (localOffset === 0xffffffff) { localOffset = Number(cd.readBigUInt64LE(cursor)); cursor += 8; }
            break;
          }
          extra += 4 + size;
        }
      }

      this.entries.set(name, { name, method, compSize, uncompSize, localOffset });
      pointer += 46 + nameLen + extraLen + commentLen;
    }
  }

  list() {
    return [...this.entries.keys()];
  }

  has(name) {
    return this.entries.has(name);
  }

  read(name) {
    const entry = this.entries.get(name);
    if (!entry) throw new Error(`zip: 没有条目 ${name}`);
    const header = this.#readAt(entry.localOffset, 30);
    if (header.readUInt32LE(0) !== 0x04034b50) throw new Error(`zip: 本地头损坏 ${name}`);
    const nameLen = header.readUInt16LE(26);
    const extraLen = header.readUInt16LE(28);
    const data = this.#readAt(entry.localOffset + 30 + nameLen + extraLen, entry.compSize);
    if (entry.method === 0) return data;
    if (entry.method === 8) return inflateRawSync(data);
    throw new Error(`zip: 不支持的压缩方法 ${entry.method}（${name}）`);
  }

  readText(name) {
    return this.read(name).toString('utf8');
  }

  close() {
    if (this.fd !== null && this.fd !== undefined) {
      try { closeSync(this.fd); } catch { /* 已关闭 */ }
      this.fd = null;
    }
  }
}

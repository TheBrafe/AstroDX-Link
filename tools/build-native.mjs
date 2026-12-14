#!/usr/bin/env node
/**
 * 编译注入用的原生库（arm64-v8a / armeabi-v7a）
 *
 *   node tools/build-native.mjs
 *
 * 产物：work/native/<abi>/libadxlink.so，打包脚本会自动塞进 APK。
 */
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, statSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const NDK = process.env.ADX_NDK || join(ROOT, 'tools', 'android-ndk-r26d');
const TOOLCHAIN = join(NDK, 'toolchains', 'llvm', 'prebuilt', 'windows-x86_64', 'bin');
const SOURCE = join(ROOT, 'client', 'native', 'adxlink.cpp');
const OUT_ROOT = join(ROOT, 'work', 'native');

const ABIS = [
  { abi: 'arm64-v8a', clang: 'aarch64-linux-android26-clang++.cmd' },
  { abi: 'armeabi-v7a', clang: 'armv7a-linux-androideabi26-clang++.cmd' },
];

function run(command, args) {
  return new Promise((done) => {
    const child = spawn(command, args, { shell: true });
    let out = '';
    child.stdout.on('data', (data) => { out += data.toString(); });
    child.stderr.on('data', (data) => { out += data.toString(); });
    child.on('close', (code) => done({ code, out }));
  });
}

if (!existsSync(SOURCE)) {
  console.error(`找不到源码 ${SOURCE}`);
  process.exit(1);
}
if (!existsSync(TOOLCHAIN)) {
  console.error(`找不到 NDK：${TOOLCHAIN}\n把 android-ndk-r26d 放到 tools/ 下，或设置 ADX_NDK`);
  process.exit(1);
}

for (const target of ABIS) {
  const outDir = join(OUT_ROOT, target.abi);
  mkdirSync(outDir, { recursive: true });
  const outSo = join(outDir, 'libadxlink.so');
  const compiler = join(TOOLCHAIN, target.clang);
  const args = [
    `"${SOURCE}"`,
    '-shared', '-fPIC', '-O2', '-std=c++17',
    '-fvisibility=hidden',
    '-Wl,--no-undefined',
    '-Wl,-z,max-page-size=16384',
    // libc++ 静态链进来，否则设备上会缺 libc++_shared.so 而加载失败
    '-static-libstdc++',
    '-o', `"${outSo}"`,
    '-llog', '-ldl', '-lm',
  ];
  console.log(`\n>>> 编译 ${target.abi}`);
  const result = await run(`"${compiler}"`, args);
  if (result.code !== 0) {
    console.error(result.out.slice(0, 4000));
    process.exit(1);
  }
  const size = statSync(outSo).size;
  console.log(`    ${outSo}  ${(size / 1024).toFixed(0)} KB`);
}
console.log('\n原生库编译完成');

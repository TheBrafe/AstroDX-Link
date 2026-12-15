#!/usr/bin/env node
/**
 * 把联机大厅注入到 AstroDX 官方 APK 里，产出一个可安装的 APK。
 *
 *   node tools/patch-apk.mjs --apk <base.apk.1> --link-version 20
 *
 * 做四件事（不碰任何游戏代码）：
 *   1. apktool 解包（保留原始 dex / 资源，只反编译清单）
 *   2. 清单里加一个独立 Activity（联机大厅）+ usesCleartextTraffic
 *   3. javac + d8 把 client/java 编成 classes2.dex
 *   4. 重新打包 → zipalign → apksigner 签名
 */
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync, copyFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { homedir, tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const IS_WINDOWS = process.platform === 'win32';

// ------------------------------------------------------------------ 参数

const args = parseArgs(process.argv.slice(2));
const baseApk = resolve(args.apk || join(homedir(), 'Downloads', 'base.apk.1'));
const outApk = resolve(args.out || join(ROOT, 'dist', 'AstroDX-Link.apk'));
if (!process.env.ADX_KEYSTORE_PASSWORD) fail('请先设置 ADX_KEYSTORE_PASSWORD');
const endpoint = new URL(args.server || 'http://10.0.2.2:8787');
if (!['http:', 'https:'].includes(endpoint.protocol) || endpoint.username || endpoint.password ||
    endpoint.pathname !== '/' || endpoint.search || endpoint.hash) fail('请指定 HTTP(S) 根地址');
const serverUrl = endpoint.origin;
const label = escapeXml(args.label || 'AstroDX 联机版');
const linkVersion = Number(args['link-version'] || 20);
if (!Number.isSafeInteger(linkVersion) || linkVersion < 8 || linkVersion > 1000000) {
  fail('--link-version 必须为 8 到 1000000 的整数');
}
const originalPackage = 'com.Reflektone.AstroDX';
const linkPackage = 'com.adxlink.astrodx';
const keystore = resolve(args.keystore || join(ROOT, 'tools', 'keystore', 'adxlink.jks'));

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (!arg.startsWith('--')) continue;
    const key = arg.slice(2);
    const next = argv[i + 1];
    if (next === undefined || next.startsWith('--')) out[key] = true;
    else { out[key] = next; i++; }
  }
  return out;
}

function escapeXml(value) {
  return value.replace(/[&<>"']/g, (character) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&apos;',
  })[character]);
}

// ------------------------------------------------------------------ 工具定位

function firstExisting(list) {
  for (const item of list) if (item && existsSync(item)) return item;
  return null;
}

const sdkRoot = firstExisting([
  process.env.ANDROID_SDK_ROOT,
  process.env.ANDROID_HOME,
  join(ROOT, 'tools', 'android-sdk'),
]);
if (!sdkRoot) fail('找不到 Android SDK。把 build-tools / platforms 放进 tools/android-sdk，或设置 ANDROID_HOME。');

const buildTools = firstExisting([
  process.env.ADX_BUILD_TOOLS,
  join(sdkRoot, 'build-tools', '34.0.0'),
  ...(existsSync(join(sdkRoot, 'build-tools'))
    ? readdirSync(join(sdkRoot, 'build-tools')).filter((v) => /^\d/.test(v)).sort().reverse().map((v) => join(sdkRoot, 'build-tools', v))
    : []),
]);
if (!buildTools) fail('找不到 build-tools。');

const androidJar = firstExisting(
  existsSync(join(sdkRoot, 'platforms'))
    ? readdirSync(join(sdkRoot, 'platforms')).sort().reverse().map((v) => join(sdkRoot, 'platforms', v, 'android.jar'))
    : [],
);
if (!androidJar) fail('找不到 platforms/android-*/android.jar。');

const d8Jar = join(buildTools, 'lib', 'd8.jar');
const apksignerJar = join(buildTools, 'lib', 'apksigner.jar');
const zipalign = firstExisting([join(buildTools, 'zipalign.exe'), join(buildTools, 'zipalign')]);
const apktoolJar = firstExisting([
  process.env.APKTOOL_JAR,
  join(ROOT, 'tools', 'apktool.jar'),
  join(ROOT, 'work', 'apktool.jar'),
]);
if (!apktoolJar) fail('找不到 apktool.jar（放到 tools/apktool.jar）。');

/** 读 <jdk>/release 里的 JAVA_VERSION，避免启动进程 */
function javaMajor(home) {
  try {
    const release = readFileSync(join(home, 'release'), 'utf8');
    const match = release.match(/JAVA_VERSION="(?:1\.)?(\d+)/);
    return match ? Number(match[1]) : 0;
  } catch {
    return 0;
  }
}

/** d8 对 JDK 24 生成的 class 文件有已知崩溃，只接受 JDK 8~17 */
function findJdk() {
  const candidates = [];
  if (process.env.ADX_JAVA_HOME) candidates.push(process.env.ADX_JAVA_HOME);
  if (process.env.JAVA_HOME) candidates.push(process.env.JAVA_HOME);
  candidates.push(
    'C:/Program Files/Microsoft/jdk-17.0.15.6-hotspot',
    'C:/Program Files/Microsoft/jdk-17',
    'C:/Program Files/Java/jdk-17',
    'C:/Program Files/Eclipse Adoptium/jdk-17',
  );
  // 目录扫描兜底
  for (const parent of ['C:/Program Files/Microsoft', 'C:/Program Files/Java', 'C:/Program Files/Eclipse Adoptium']) {
    if (!existsSync(parent)) continue;
    for (const name of readdirSync(parent)) {
      if (/jdk/i.test(name)) candidates.push(join(parent, name));
    }
  }
  const onPath = findOnPath(IS_WINDOWS ? 'javac.exe' : 'javac');
  if (onPath) candidates.push(dirname(dirname(onPath)));

  const usable = [];
  for (const home of candidates) {
    const javac = join(home, 'bin', IS_WINDOWS ? 'javac.exe' : 'javac');
    if (!existsSync(javac)) continue;
    const major = javaMajor(home);
    if (major >= 8 && major <= 17) usable.push({ home, javac, java: join(home, 'bin', IS_WINDOWS ? 'java.exe' : 'java'), major });
  }
  // 越接近 17 越优先
  usable.sort((a, b) => b.major - a.major);
  return usable[0] || null;
}

function findOnPath(name) {
  const pathValue = process.env.PATH || '';
  for (const dir of pathValue.split(IS_WINDOWS ? ';' : ':')) {
    const full = join(dir, name);
    if (existsSync(full)) return full;
  }
  return null;
}

function keytoolPath(jdk) {
  const candidate = jdk ? join(jdk.home, 'bin', IS_WINDOWS ? 'keytool.exe' : 'keytool') : findOnPath(IS_WINDOWS ? 'keytool.exe' : 'keytool');
  return candidate;
}

// ------------------------------------------------------------------ 进程工具

function run(command, commandArgs, options = {}) {
  return new Promise((resolvePromise, rejectPromise) => {
    const child = spawn(command, commandArgs, {
      stdio: options.quiet ? ['ignore', 'pipe', 'pipe'] : 'inherit',
      cwd: options.cwd || ROOT,
    });
    let stdout = '';
    let stderr = '';
    if (options.quiet) {
      child.stdout.on('data', (d) => { stdout += d.toString(); });
      child.stderr.on('data', (d) => { stderr += d.toString(); });
    }
    child.on('error', rejectPromise);
    child.on('close', (code) => {
      if (code === 0) return resolvePromise({ stdout, stderr });
      rejectPromise(new Error(`${command} 退出码 ${code}${stderr ? '\n' + stderr.slice(-1200) : ''}`));
    });
  });
}

function stamp() {
  const d = new Date();
  const pad = (n, w = 2) => String(n).padStart(w, '0');
  return `${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}-${pad(d.getHours())}${pad(d.getMinutes())}${pad(d.getSeconds())}`;
}

function fail(message) {
  console.error(`\n[失败] ${message}\n`);
  process.exit(1);
}

function step(message) {
  console.log(`\n>>> ${message}`);
}

// ------------------------------------------------------------------ 主流程

async function main() {
  if (!existsSync(baseApk)) fail(`找不到基础 APK：${baseApk}`);
  if (!args.apk && createHash('sha256').update(readFileSync(baseApk)).digest('hex') !== '80b6fe77e65e1606ed55f1be6d855abfb640aa07756262b704eeeb903ca07416') {
    fail('默认底包与 link.14 使用的版本不符，请用 --apk 指定目标游戏底包。');
  }
  const jdk = findJdk();
  if (!jdk) fail('找不到 JDK（需要 javac，建议 JDK 17）。');
  console.log(`JDK       : ${jdk.home}`);
  console.log(`build-tools: ${buildTools}`);
  console.log(`基础 APK  : ${baseApk}`);

  // aapt2 / zipalign 是原生程序，遇到中文路径会读不到目录，所以临时工作目录放在纯 ASCII 路径下
  const buildRoot = resolve(args.workdir || join(tmpdir(), 'adxlink-public-build'));
  const hash = createHash('sha1').update(statSync(baseApk).size + ':' + baseApk).digest('hex').slice(0, 10);
  const workDir = join(buildRoot, hash);
  mkdirSync(workDir, { recursive: true });
  const decodeDir = join(workDir, 'decode');
  // 每次构建用新目录，避免批量删除（也方便回滚上一个产物）
  const buildDir = join(workDir, `build-${stamp()}`);
  const classesDir = join(buildDir, 'classes');
  const dexDir = join(buildDir, 'dex');
  mkdirSync(classesDir, { recursive: true });
  mkdirSync(dexDir, { recursive: true });

  // 1. 解包
  if (!existsSync(join(decodeDir, 'AndroidManifest.xml'))) {
    step('解包 APK（apktool，保留原始 dex 与资源）');
    await run(jdk.java, ['-jar', apktoolJar, 'd', '-s', '-f', '-o', decodeDir, baseApk]);
  } else {
    console.log('· 复用已解包目录');
  }

  // 2. 改清单
  step('注入清单：联机大厅 Activity');
  const metadataPath = join(decodeDir, 'apktool.yml');
  const metadata = readFileSync(metadataPath, 'utf8')
    .replace(/^(\s+versionCode:)[^\r\n]*/m, (_, prefix) => `${prefix} ${linkVersion + 3}`)
    .replace(/^(\s+versionName:\s*)([^\r\n]+)/m, (_, prefix, version) =>
      `${prefix}${version.trim().replace(/-link\.\d+$/, '')}-link.${linkVersion}`);
  writeFileSync(metadataPath, metadata, 'utf8');
  const manifestPath = join(decodeDir, 'AndroidManifest.xml');
  let manifest = readFileSync(manifestPath, 'utf8');
  const packageName = manifest.match(/<manifest\b[^>]*\bpackage="([^"]+)"/)?.[1];
  if (packageName !== originalPackage && packageName !== linkPackage) {
    fail('基础 APK 的包名与 AstroDX Android 版不匹配。');
  }
  manifest = manifest.replace(/(<manifest\b[^>]*\bpackage=")[^"]+/, (_match, prefix) => prefix + linkPackage);

  // NativeFileSO builds its provider authority from Context.getPackageName().
  const providerPrefix = 'com.keiwando.nativefileso.';
  manifest = manifest.replaceAll(
    `${providerPrefix}${originalPackage}.fileprovider`,
    `${providerPrefix}${linkPackage}.fileprovider`,
  );
  manifest = manifest.replace(/<application\b[^>]*>/, (tag) => {
    const attribute = `android:label="${label}"`;
    return /\bandroid:label=/.test(tag)
      ? tag.replace(/android:label="[^"]*"/, () => attribute)
      : tag.replace('<application', () => `<application ${attribute}`);
  });
  if (!/\bandroid:appComponentFactory=/.test(manifest)) {
    manifest = manifest.replace('<application', '<application android:appComponentFactory="com.adxlink.LinkComponentFactory"');
  }

  if (!/android:usesCleartextTraffic=/.test(manifest)) {
    manifest = manifest.replace(/<application\s/, '<application android:usesCleartextTraffic="true" ');
    console.log('· 允许明文 HTTP（局域网/自建服务器直接用 http://）');
  }

  manifest = manifest.replace(/\s*<activity android:name="com\.adxlink\.LinkActivity"[^>]*(?:\/>|>[\s\S]*?<\/activity>)/g, '');

  // 谱面下载：独立界面（和联机无关），从游戏首页打开
  const downloadName = 'com.adxlink.DownloadActivity';
  const downloadBlock = [
    `        <activity android:name="${downloadName}"`,
    `            android:label="${label} 谱面下载"`,
    '            android:exported="true"',
    '            android:process=":link"',
    '            android:launchMode="singleTop"',
    '            android:configChanges="density|fontScale|keyboard|keyboardHidden|layoutDirection|locale|orientation|screenLayout|screenSize|smallestScreenSize|uiMode"',
    '            android:theme="@android:style/Theme.Material.Light.NoActionBar" />',
    '',
  ].join('\n');
  const downloadPattern = new RegExp(
    `<activity android:name="com\\.adxlink\\.DownloadActivity"[\\s\\S]*?</activity>|<activity android:name="com\\.adxlink\\.DownloadActivity"[\\s\\S]*?/>`);
  if (downloadPattern.test(manifest)) {
    manifest = manifest.replace(downloadPattern, downloadBlock.trim());
    console.log(`· 更新 ${downloadName}`);
  } else {
    const closing = manifest.indexOf('</application>');
    if (closing < 0) fail('清单里找不到 </application>。');
    manifest = manifest.slice(0, closing) + downloadBlock + manifest.slice(closing);
    console.log(`· 新增 Activity ${downloadName}（独立下载界面）`);
  }

  // 2a. 注入 Application（游戏进程里加载原生库，做场景探测 + 开谱）
  if (!manifest.includes('com.adxlink.UpdateActivity')) {
    const update = [
      '        <activity android:name="com.adxlink.UpdateActivity"',
      '            android:exported="false" android:process=":link"',
      '            android:screenOrientation="landscape"',
      '            android:theme="@android:style/Theme.Material.Light.NoActionBar" />',
      '',
    ].join('\n');
    manifest = manifest.replace('</application>', update + '</application>');
  }
  if (!manifest.includes('android.permission.REQUEST_INSTALL_PACKAGES')) {
    manifest = manifest.replace('<application', '<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />\n    <application');
  }
  if (!manifest.includes('android.intent.action.INSTALL_PACKAGE')) {
    const installerQuery = [
      '        <intent>',
      '            <action android:name="android.intent.action.INSTALL_PACKAGE" />',
      '            <data android:scheme="content" android:mimeType="application/vnd.android.package-archive" />',
      '        </intent>',
    ].join('\n');
    manifest = manifest.includes('</queries>')
      ? manifest.replace('</queries>', installerQuery + '\n    </queries>')
      : manifest.replace('<application', '<queries>\n' + installerQuery + '\n    </queries>\n    <application');
  }

  if (!manifest.includes('com.adxlink.LinkApp')) {
    manifest = manifest.replace('<application',
      '<application android:name="com.adxlink.LinkApp"', 1);
    console.log('· 注入 Application com.adxlink.LinkApp（原生层入口）');
  } else {
    console.log('· Application 已注入过，跳过');
  }

  // 2a-2. 原生库放进 lib/<abi>/
  const nativeRoot = join(ROOT, 'work', 'native');
  if (existsSync(nativeRoot)) {
    for (const abi of readdirSync(nativeRoot)) {
      const so = join(nativeRoot, abi, 'libadxlink.so');
      if (!existsSync(so)) continue;
      const targetDir = join(decodeDir, 'lib', abi);
      mkdirSync(targetDir, { recursive: true });
      copyFileSync(so, join(targetDir, 'libadxlink.so'));
      console.log(`· 原生库 lib/${abi}/libadxlink.so（${(statSync(so).size / 1024).toFixed(0)} KB）`);
    }
  } else {
    console.log('  ⚠ 没有原生库（先跑 node tools/build-native.mjs），本次不带 il2cpp 开谱能力');
  }

  // 自动选谱已经改成原生层直接调游戏自己的接口，不再需要无障碍服务

  // 2c. 旧的悬浮窗方案已经废弃：入口现在直接加进 ADX 自己的窗口，不需要悬浮窗权限，
  //     也不会盖在别的应用上。这里顺手把之前版本留下的权限/服务声明清掉。
  manifest = manifest.replace(/\s*<uses-permission android:name="android\.permission\.SYSTEM_ALERT_WINDOW"\s*\/>/g, '');
  // 解包目录是复用的，旧版本注入过的无障碍服务声明要一并清掉
  manifest = manifest.replace(/\s*<service android:name="com\.adxlink\.AutoService"[\s\S]*?<\/service>/g, '');
  // 解包目录复用时，旧的类/资源也要清掉，否则 dump 出来会看到已经不存在的 AutoService
  for (const stale of ['AutoService', 'Overlay', 'OverlayService']) {
    rmSync(join(decodeDir, 'assets', 'adxlink', stale + '.class'), { force: true });
  }
  const clientAssets = join(decodeDir, 'assets', 'adxlink');
  const cards = join(ROOT, 'client', 'assets', 'songcards');
  mkdirSync(clientAssets, { recursive: true });
  copyFileSync(join(ROOT, 'server/lib/dan-courses.json'), join(clientAssets,'dan-courses.json'));
  const cardTarget = join(clientAssets, 'songcards');
  mkdirSync(cardTarget, { recursive: true });
  for (const name of readdirSync(cards)) copyFileSync(join(cards, name), join(cardTarget, name));
  const dxSource = join(ROOT, 'client', 'assets', 'dx');
  const dxTarget = join(clientAssets, 'dx');
  mkdirSync(dxTarget, { recursive: true });
  for (const name of readdirSync(dxSource).filter(name => name.endsWith('.png'))) {
    copyFileSync(join(dxSource, name), join(dxTarget, name));
  }
  mkdirSync(clientAssets, { recursive: true });
  if (existsSync(join(ROOT, 'client', 'assets', 'lobby-art.png'))) copyFileSync(join(ROOT, 'client', 'assets', 'lobby-art.png'), join(clientAssets, 'lobby-art.png'));
  copyFileSync(join(ROOT, 'client', 'assets', 'chart-metadata.json'), join(clientAssets, 'chart-metadata.json'));
  rmSync(join(decodeDir, 'res', 'xml', 'adxlink_auto.xml'), { force: true });
  manifest = manifest.replace(/\s*<service android:name="com\.adxlink\.OverlayService"[\s\S]*?\/>/g, '');

  // Remove the shortcut installed by previous releases.
  manifest = manifest.replace(/\s*<meta-data android:name="android\.app\.shortcuts" android:resource="@xml\/adxlink_shortcuts"\s*\/>/g, '');
  rmSync(join(decodeDir, 'res', 'xml', 'adxlink_shortcuts.xml'), { force: true });

  writeFileSync(manifestPath, manifest, 'utf8');
  if (IS_WINDOWS) {
    await run('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File',
      join(ROOT, 'tools', 'brand-icon.ps1'), '-Resources', join(decodeDir, 'res'),
      '-Originals', join(workDir, 'original-icons')]);
  }

  // 3. 编译客户端
  step('编译联机客户端（javac + d8）');
  const sources = collectJava(join(ROOT, 'client', 'java'));
  if (sources.length === 0) fail('client/java 里没有源码。');

  const defaultsPath = join(buildDir, 'Defaults.java');
  sources.push(defaultsPath);
  writeFileSync(defaultsPath, [
    'package com.adxlink;',
    '',
    '/** 由 tools/patch-apk.mjs 生成：安装包内置的默认服务器地址 */',
    'final class Defaults {',
    `    static final String DEFAULT_SERVER = ${JSON.stringify(serverUrl || '')};`,
    '',
    '    private Defaults() {}',
    '}',
    '',
  ].join('\n'), 'utf8');

  await run(jdk.javac, [
    '-g', '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-Xlint:-options',
    '-classpath', androidJar,
    '-d', classesDir,
    ...sources,
  ], { quiet: true });

  const clientJar = join(buildDir, 'client-classes.jar');
  await run(join(jdk.home, 'bin', IS_WINDOWS ? 'jar.exe' : 'jar'), ['cf', clientJar, '-C', classesDir, '.']);
  await run(jdk.java, [
    '-cp', d8Jar, 'com.android.tools.r8.D8',
    '--min-api', '25',
    '--lib', androidJar,
    '--output', dexDir,
    clientJar,
  ], { quiet: true });

  const dexPath = join(dexDir, 'classes.dex');
  if (!existsSync(dexPath)) fail('d8 没有产出 classes.dex。');
  console.log(`· classes.dex ${(statSync(dexPath).size / 1024).toFixed(1)} KB`);

  // apktool 会把解包目录里的 classes*.dex 一起打回去
  const gameDex = readdirSync(decodeDir).filter((name) => /^classes\d*\.dex$/.test(name)
    && !readFileSync(join(decodeDir, name)).includes(Buffer.from('Lcom/adxlink/LinkActivity;')));
  const nextDex = 1 + Math.max(...gameDex.map((name) => Number(name.slice(7, -4)) || 1));
  copyFileSync(dexPath, join(decodeDir, `classes${nextDex}.dex`));

  // 4. 重新打包
  step('重新打包');
  const unsignedApk = join(buildDir, 'unsigned.apk');
  await run(jdk.java, ['-jar', apktoolJar, 'b', decodeDir, '-o', unsignedApk]);

  step('对齐 + 签名');
  const alignedApk = join(buildDir, 'aligned.apk');
  await run(zipalign, ['-p', '-f', '4', unsignedApk, alignedApk]);

  if (!existsSync(keystore)) {
    mkdirSync(dirname(keystore), { recursive: true });
    const keytool = keytoolPath(jdk);
    if (!keytool) fail('找不到 keytool，无法生成签名密钥。');
    console.log('· 生成签名密钥 tools/keystore/adxlink.jks');
    await run(keytool, [
      '-genkeypair', '-v',
      '-keystore', keystore,
      '-alias', 'adxlink',
      '-keyalg', 'RSA', '-keysize', '2048', '-validity', '36500',
      '-storepass:env', 'ADX_KEYSTORE_PASSWORD', '-keypass:env', 'ADX_KEYSTORE_PASSWORD',
      '-dname', 'CN=ADX Link, OU=adxlink, O=adxlink, L=, ST=, C=CN',
    ], { quiet: true });
  }

  mkdirSync(dirname(outApk), { recursive: true });
  const signedApk = join(buildDir, 'signed.apk');
  await run(jdk.java, [
    '-jar', apksignerJar, 'sign',
    '--ks', keystore,
    '--ks-pass', 'env:ADX_KEYSTORE_PASSWORD',
    '--key-pass', 'env:ADX_KEYSTORE_PASSWORD',
    '--v1-signing-enabled', 'true',
    '--v2-signing-enabled', 'true',
    '--min-sdk-version', '25',
    '--out', signedApk,
    alignedApk,
  ], { quiet: true });

  // 原生工具都在 ASCII 目录里跑，最后用 Node 拷回项目目录（Node 处理中文路径没问题）
  if (existsSync(outApk)) rmSync(outApk, { force: true });
  copyFileSync(signedApk, outApk);

  // 5. 校验
  step('校验产物');
  const verify = await run(jdk.java, ['-jar', apksignerJar, 'verify', '--print-certs', signedApk], { quiet: true });
  console.log(verify.stdout.trim().split('\n').slice(0, 3).join('\n'));

  const size = (statSync(outApk).size / 1048576).toFixed(1);
  const baseSize = (statSync(baseApk).size / 1048576).toFixed(1);
  console.log(`\n完成：${outApk}`);
  console.log(`体积：${size} MB（原始 ${baseSize} MB）`);
  if (serverUrl) console.log(`内置服务器：${serverUrl}`);
  console.log(`\n安装应用：${linkPackage}。可和官方版同时安装，两个版本分别保存谱面与成绩。`);
}

function collectJava(dir) {
  return walkFiles(dir).filter((f) => f.endsWith('.java'));
}

function walkFiles(dir) {
  const out = [];
  const walk = (current) => {
    for (const entry of readdirSync(current, { withFileTypes: true })) {
      const full = join(current, entry.name);
      if (entry.isDirectory()) walk(full);
      else out.push(full);
    }
  };
  walk(dir);
  return out;
}

main().catch((error) => fail(error.message));

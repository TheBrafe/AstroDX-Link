#!/usr/bin/env node
/**
 * 离线核对产物：确认注入真的进去了。
 *
 *   node tools/verify-apk.mjs --apk dist/AstroDX-Link.apk [--base work/2.2.0.0023.apk]
 */
import { spawn } from 'node:child_process';
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { unzipEntries } from '../server/lib/zip.mjs';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

const args = {};
for (let i = 2; i < process.argv.length; i++) {
  const arg = process.argv[i];
  if (!arg.startsWith('--')) continue;
  const next = process.argv[i + 1];
  if (next && !next.startsWith('--')) { args[arg.slice(2)] = next; i++; }
  else args[arg.slice(2)] = true;
}

const apk = resolve(args.apk || join(ROOT, 'dist', 'AstroDX-Link.apk'));
const baseApk = args.base ? resolve(args.base) : null;
const linkPackage = 'com.adxlink.astrodx';

const sdkRoot = [process.env.ANDROID_SDK_ROOT, process.env.ANDROID_HOME, join(ROOT, 'tools', 'android-sdk')].find((p) => p && existsSync(p));
const buildTools = sdkRoot && join(sdkRoot, 'build-tools', readdirSync(join(sdkRoot, 'build-tools')).sort().reverse()[0]);
const aapt2 = buildTools && [join(buildTools, 'aapt2.exe'), join(buildTools, 'aapt2')].find(existsSync);
const apksignerJar = buildTools && join(buildTools, 'lib', 'apksigner.jar');

let pass = 0;
let fail = 0;
function check(name, ok, detail = '') {
  if (ok) { pass++; console.log(`  ✓ ${name}`); }
  else { fail++; console.log(`  ✗ ${name}${detail ? ' → ' + detail : ''}`); }
}

function run(command, commandArgs) {
  return new Promise((done) => {
    const child = spawn(command, commandArgs);
    let out = '';
    let err = '';
    child.stdout.on('data', (d) => { out += d.toString(); });
    child.stderr.on('data', (d) => { err += d.toString(); });
    child.on('error', () => done({ code: -1, out, err }));
    child.on('close', (code) => done({ code, out, err }));
  });
}

async function main() {
  if (!existsSync(apk)) {
    console.error(`找不到 ${apk}`);
    process.exit(1);
  }
  console.log(`检查：${apk}（${(statSync(apk).size / 1048576).toFixed(1)} MB）\n`);

  const entries = unzipEntries(readFileSync(apk));
  const names = new Set(entries.map((e) => e.name));
  const byName = new Map(entries.map((e) => [e.name, e]));

  console.log('[结构]');
  check('classes.dex（游戏本体 dex）', names.has('classes.dex'));
  const clientDex = entries.find((entry) => /^classes\d+\.dex$/.test(entry.name)
    && entry.data.includes(Buffer.from('Lcom/adxlink/LinkActivity;')));
  check('联机大厅 dex', Boolean(clientDex));
  check('resources.arsc', names.has('resources.arsc'));
  check('AndroidManifest.xml', names.has('AndroidManifest.xml'));
  const libs = [...names].filter((n) => n.startsWith('lib/'));
  const assets = [...names].filter((n) => n.startsWith('assets/'));
  check(`lib/ ${libs.length} 个原生库`, libs.length > 0);
  check(`assets/ ${assets.length} 个资源`, assets.length > 0);

  console.log('\n[联机类]');
  if (clientDex) {
    const dex = clientDex.data;
    for (const cls of ['LinkActivity', 'LobbyHost', 'GameUi', 'Api', 'Charts', 'Store', 'UiKit', 'Defaults',
      'Auto', 'GameEntry', 'DownloadActivity', 'LinkApp', 'CoverLoader', 'ChartAdapter']) {
      check(`com.adxlink.${cls}`, dex.includes(Buffer.from(`Lcom/adxlink/${cls};`)));
    }
    for (const gone of ['AutoService', 'Overlay', 'OverlayService']) {
      check(`旧类已移除 ${gone}`, !dex.includes(Buffer.from(`Lcom/adxlink/${gone};`)));
    }
  }

  console.log('\n[清单]');
  if (aapt2) {
    const badging = await run(aapt2, ['dump', 'badging', apk]);
    const installedPackage = badging.out.match(/^package: name='([^']+)'/m)?.[1];
    check(`联机版应用标识 ${linkPackage}`, installedPackage === linkPackage, installedPackage);
    const launchers = [...badging.out.matchAll(/launchable-activity: name='([^']+)'/g)].map((m) => m[1]);
    check('联机版的唯一桌面入口启动 Unity 游戏', launchers.length === 1
      && launchers[0] === 'com.unity3d.player.UnityPlayerActivity', launchers.join(','));
    check('大厅不再占桌面图标', !launchers.includes('com.adxlink.LinkActivity'), launchers.join(','));

    const tree = await run(aapt2, ['dump', 'xmltree', '--file', 'AndroidManifest.xml', apk]);
    const providerAuthority = `com.keiwando.nativefileso.${linkPackage}.fileprovider`;
    check('文件分享使用联机版的独立地址', tree.out.includes(`="${providerAuthority}"`));
    check('联机大厅直接使用主游戏窗口', !tree.out.includes('com.adxlink.LinkActivity')
      && !tree.out.includes(`="${linkPackage}.lobby"`));
    check('允许明文 HTTP', /usesCleartextTraffic.*=true/.test(tree.out));
    check('独立进程 :link', /process.*=":link"/.test(tree.out));
    check('联机流程不使用无障碍服务',
      !/BIND_ACCESSIBILITY_SERVICE/.test(tree.out) && !/com\.adxlink\.AutoService/.test(tree.out));
    check('游戏内入口不再需要悬浮窗服务', !/com\.adxlink\.OverlayService/.test(tree.out));
    check('谱面下载是独立界面', /com\.adxlink\.DownloadActivity/.test(tree.out));
    check('DownloadActivity 使用下载进程', /DownloadActivity[\s\S]{0,240}?:link/.test(tree.out));
    check('桌面快捷方式已移除', !/android\.app\.shortcuts/.test(tree.out));
    check('不再声明 SYSTEM_ALERT_WINDOW（入口在游戏窗口里）', !/SYSTEM_ALERT_WINDOW/.test(tree.out));
    check('注入 Application（原生层入口）', /com\.adxlink\.LinkApp/.test(tree.out));
    check('targetSdk 未改动', /targetSdkVersion.*=36/.test(tree.out));
    if (baseApk && existsSync(baseApk)) {
      const basePermissions = await run(aapt2, ['dump', 'permissions', baseApk]);
      const linkPermissions = await run(aapt2, ['dump', 'permissions', apk]);
      const declaredPermissions = (output) => output.split(/\r?\n/).filter((line) => /^uses-permission/.test(line)).sort();
      const installPermission = /^uses-permission: name='android\.permission\.REQUEST_INSTALL_PACKAGES'$/;
      const installedPermissions = declaredPermissions(linkPermissions.out);
      check('在线更新声明安装来源权限', installedPermissions.some((line) => installPermission.test(line)));
      check('常规权限与原版一致', basePermissions.code === 0 && linkPermissions.code === 0
        && JSON.stringify(declaredPermissions(basePermissions.out).filter((line) => !installPermission.test(line)))
          === JSON.stringify(installedPermissions.filter((line) => !installPermission.test(line))));
    }
  } else {
    console.log('  （跳过：找不到 aapt2）');
  }

  console.log('\n[签名]');
  const jdkJava = [process.env.ADX_JAVA_HOME, process.env.JAVA_HOME].filter(Boolean).map((h) => join(h, 'bin', 'java.exe')).find(existsSync)
    || 'java';
  if (apksignerJar && existsSync(apksignerJar)) {
    const verify = await run(jdkJava, ['-jar', apksignerJar, 'verify', '--print-certs', apk]);
    check('apksigner 验签通过', verify.code === 0, verify.err.slice(0, 200));
    const dn = (verify.out.match(/certificate DN: (.+)/) || [])[1];
    if (dn) console.log(`    签名为：${dn.trim()}`);
  } else {
    console.log('  （跳过：找不到 apksigner）');
  }

  console.log('\n[与原始 APK 对比]');
  if (baseApk && existsSync(baseApk)) {
    const baseEntries = unzipEntries(readFileSync(baseApk));
    const baseNames = new Set(baseEntries.map((e) => e.name));
    const missing = [...baseNames].filter((n) => !names.has(n) && !n.startsWith('META-INF/') && !n.startsWith('res/'));
    check('原有条目没有丢（忽略 res 重命名与签名）', missing.length === 0, missing.slice(0, 5).join(','));
    for (const original of baseEntries.filter((entry) => /^classes\d*\.dex$/.test(entry.name))) {
      const rebuilt = byName.get(original.name);
      check(`${original.name} 与原始完全一致`, !!rebuilt && Buffer.from(original.data).equals(rebuilt.data));
    }
  } else {
    console.log('  （跳过：没传 --base）');
  }

  console.log('\n[原生层]');
  for (const abi of ['arm64-v8a', 'armeabi-v7a']) {
    const so = byName.get(`lib/${abi}/libadxlink.so`);
    check(`lib/${abi}/libadxlink.so`, Boolean(so), so ? `${Math.round(so.data.length / 1024)} KB` : '没打进去');
  }

  console.log('\n[自动操作能力]');
  check('自动选谱不依赖无障碍/悬浮窗配置', !names.has('res/xml/adxlink_auto.xml'));

  console.log(`\n结果：${pass} 通过，${fail} 失败`);
  process.exit(fail === 0 ? 0 : 1);
}

main();

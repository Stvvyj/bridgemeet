#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..');
const indexSrc = path.join(repoRoot, 'index.html');
const androidAssetDst = path.join(repoRoot, 'android', 'app', 'src', 'main', 'assets', 'www', 'index.html');
const manifestPath = path.join(repoRoot, 'ota-manifest.json');

const args = process.argv.slice(2);
const getArg = (flag, fallback = '') => {
  const i = args.indexOf(flag);
  return i >= 0 && args[i + 1] ? args[i + 1] : fallback;
};

if (!fs.existsSync(indexSrc)) {
  throw new Error('Missing root index.html');
}

const htmlBytes = fs.readFileSync(indexSrc);
const webSha256 = crypto.createHash('sha256').update(htmlBytes).digest('hex');

fs.mkdirSync(path.dirname(androidAssetDst), { recursive: true });
fs.writeFileSync(androidAssetDst, htmlBytes);

let existing = {};
if (fs.existsSync(manifestPath)) {
  try {
    existing = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  } catch {
    existing = {};
  }
}

const webVersion = getArg('--web-version', existing.webVersion || '3.1.0');
const apkVersionCode = Number(getArg('--apk-code', String(existing.apkVersionCode || 1))) || 1;
const apkVersionName = getArg('--apk-version', existing.apkVersionName || webVersion);
const apkUrl = getArg(
  '--apk-url',
  existing.apkUrl || `https://github.com/Stvvyj/bridgemeet/releases/download/v${apkVersionName}/BridgeMeet-v${apkVersionName}.apk`
);
const apkFile = getArg('--apk-file', '');
let apkSha256 = existing.apkSha256 || '';
if (apkFile && fs.existsSync(apkFile)) {
  apkSha256 = crypto.createHash('sha256').update(fs.readFileSync(apkFile)).digest('hex');
}
const releaseNotes = getArg(
  '--notes',
  existing.releaseNotes ||
    '• 企業會議紀錄範本（含部門歸類待辦＋純前端 Word .docx 匯出＋本機同步資料夾／原生分享）\n• 深淺／跟隨系統主題、對話排序與防捲動干擾、會議室投影大字模式、桌面浮動字幕 (PiP)\n• Android 防睡眠＋關閉螢幕背景持續錄音轉錄＋雙層 OTA 自動更新'
);

const manifest = {
  webVersion,
  webUrl: 'https://stvvyj.github.io/bridgemeet/index.html',
  webSha256,
  apkVersionCode,
  apkVersionName,
  apkUrl,
  apkSha256,
  releaseNotes,
  updatedAt: new Date().toISOString(),
};

fs.writeFileSync(manifestPath, JSON.stringify(manifest, null, 2) + '\n');
console.log(`Synced index.html -> ${path.relative(repoRoot, androidAssetDst)}`);
console.log(`Updated ota-manifest.json: webVersion=${webVersion}, webSha256=${webSha256.slice(0, 12)}..., apkVersion=${apkVersionName} (code ${apkVersionCode})`);

/* 发布脚本：由构建好的 APK 生成 GitHub 版本清单 releases/version.json 与 Release 说明
 * 用法：node tools/release.mjs [apk-path] [--notes "更新说明"] [--notes-file path]
 * 更新说明优先取参数，其次取 releases/notes/<版本>.md，最后用默认文案
 * 版本清单同时被应用内更新读取：
 *   1) GitHub Release 资产 version.json（https://github.com/<repo>/releases/latest/download/version.json）
 *   2) 仓库内 releases/version.json（raw 回退）
 *   3) 云屿软件中心 /api/apps/club.yunyu.ledger/latest（局域网优先）
 */
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
const args = process.argv.slice(2);
const notesIdx = args.indexOf('--notes');
const notesFileIdx = args.indexOf('--notes-file');
const notesFlagValue = notesIdx >= 0 ? args[notesIdx + 1] : null;
const notesFileValue = notesFileIdx >= 0 ? args[notesFileIdx + 1] : null;
let notes = null;
if (notesFlagValue) notes = notesFlagValue;
else if (notesFileValue && fs.existsSync(notesFileValue)) notes = fs.readFileSync(notesFileValue, 'utf8').trim();
const apkArg = args.find(a => !a.startsWith('--') && a !== notesFlagValue && a !== notesFileValue);

const candidates = apkArg ? [apkArg] : [
  path.join(root, 'dist', 'yunyu-ledger.apk'),
  path.join(root, 'dist', '云屿记账.apk'),
  path.join(root, 'android', 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk'),
  path.join(root, 'android', 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk')
];
const apk = candidates.find(p => fs.existsSync(p));
if (!apk) {
  console.error('未找到 APK，请先运行 bash tools/build-apk.sh release 或指定路径');
  process.exit(1);
}
const pkg = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8'));
const version = pkg.version;

const gradleFile = path.join(root, 'android', 'app', 'build.gradle');
const gradle = fs.existsSync(gradleFile) ? fs.readFileSync(gradleFile, 'utf8') : '';
const codeMatch = gradle.match(/versionCode\s+(\d+)/);
const nameMatch = gradle.match(/versionName\s+"([^"]+)"/);
const code = codeMatch ? Number(codeMatch[1]) : 1;
if (nameMatch && nameMatch[1] !== version) {
  console.error(`版本不一致：package.json=${version}，android/app/build.gradle versionName=${nameMatch[1]}（先运行 bump-version 或修正后再发布）`);
  process.exit(1);
}

if (!notes) {
  const noteFile = path.join(root, 'releases', 'notes', `${version}.md`);
  if (fs.existsSync(noteFile)) notes = fs.readFileSync(noteFile, 'utf8').trim();
}
const buf = fs.readFileSync(apk);
const sha256 = crypto.createHash('sha256').update(buf).digest('hex');
const manifestPath = path.join(root, 'releases', 'version.json');

const manifest = {
  version,
  code,
  minAndroid: 8,
  publishedAt: new Date().toISOString().slice(0, 10),
  notes: notes || `云屿记账 v${version} 新版本发布`,
  apk: { name: `yunyu-ledger-${version}.apk`, size: buf.length, sha256 }
};
fs.mkdirSync(path.dirname(manifestPath), { recursive: true });
fs.writeFileSync(manifestPath, JSON.stringify(manifest, null, 2) + '\n', 'utf8');

/* Release 页面正文（markdown） */
const releaseNotes = [
  `## 云屿记账 v${version}`,
  '',
  manifest.notes,
  '',
  '| 项目 | 信息 |',
  '| --- | --- |',
  `| 安装包 | \`${manifest.apk.name}\` |`,
  `| 大小 | ${(buf.length / 1024 / 1024).toFixed(2)} MB |`,
  `| versionCode | ${code} |`,
  `| SHA-256 | \`${sha256}\` |`,
  '',
  '> 应用内「我的 → 版本与更新」会依次读取：云屿软件中心（局域网，若已填写地址）→ 本 Release 的 `version.json` → 仓库 `releases/version.json`。下载完成后校验 SHA-256 再调起系统安装；更新会覆盖安装并保留本机账本数据。',
  ''
].join('\n');
const distDir = path.join(root, 'dist');
fs.mkdirSync(distDir, { recursive: true });
fs.writeFileSync(path.join(distDir, 'release-notes.md'), releaseNotes, 'utf8');

console.log('已生成版本清单:', manifestPath);
console.log(JSON.stringify(manifest, null, 2));
console.log('已生成 Release 说明: ' + path.join(distDir, 'release-notes.md'));
console.log(`下一步：提交 releases/version.json，并在 GitHub Release v${version} 上传 ${manifest.apk.name} 与 version.json（CI 会自动完成）`);

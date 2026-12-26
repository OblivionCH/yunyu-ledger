/* 版本升级脚本：同步 package.json / Android versionCode+versionName / 云屿记账.html 的 APP_VERSION / web/index.html
 * 用法：node tools/bump-version.mjs <x.y.z> [--notes "更新说明"] [--notes-file path]
 * 之后执行 git add -A && git commit && git tag v<x.y.z> && git push origin main --tags，
 * GitHub Actions 会自动构建签名 APK、生成 releases/version.json 并发布 Release。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
const args = process.argv.slice(2);
const version = args.find(a => /^\d+\.\d+\.\d+$/.test(a));
if (!version) {
  console.error('用法: node tools/bump-version.mjs <x.y.z> [--notes "更新说明"] [--notes-file path]');
  process.exit(1);
}

function cmpVer(a, b) {
  const pa = String(a).split('.').map(Number);
  const pb = String(b).split('.').map(Number);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] || 0) - (pb[i] || 0);
    if (d !== 0) return d > 0 ? 1 : -1;
  }
  return 0;
}

const pkgPath = path.join(root, 'package.json');
const pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8'));
const oldVersion = pkg.version;
if (cmpVer(version, oldVersion) <= 0) {
  console.error(`版本号必须大于当前版本 ${oldVersion}：${version}`);
  process.exit(1);
}
pkg.version = version;
fs.writeFileSync(pkgPath, JSON.stringify(pkg, null, 2) + '\n', 'utf8');

/* Android：versionCode 自增，versionName 同步 */
const gradlePath = path.join(root, 'android', 'app', 'build.gradle');
let gradle = fs.readFileSync(gradlePath, 'utf8');
const codeMatch = gradle.match(/versionCode\s+(\d+)/);
const oldCode = codeMatch ? Number(codeMatch[1]) : 1;
const newCode = oldCode + 1;
gradle = gradle.replace(/versionCode\s+\d+/, 'versionCode ' + newCode)
               .replace(/versionName\s+"[^"]+"/, 'versionName "' + version + '"');
fs.writeFileSync(gradlePath, gradle, 'utf8');

/* H5 成品：APP_VERSION 内嵌，随后同步成 web/index.html 供 APK 打包 */
const htmlPath = path.join(root, '云屿记账.html');
let html = fs.readFileSync(htmlPath, 'utf8');
if (!/const APP_VERSION='[^']+'/.test(html)) {
  console.error('云屿记账.html 中未找到 APP_VERSION');
  process.exit(1);
}
html = html.replace(/const APP_VERSION='[^']+'/, `const APP_VERSION='${version}'`);
fs.writeFileSync(htmlPath, html, 'utf8');
fs.mkdirSync(path.join(root, 'web'), { recursive: true });
fs.copyFileSync(htmlPath, path.join(root, 'web', 'index.html'));

/* 更新说明：--notes 优先，其次 --notes-file；缺省时生成一条基础说明 */
const notesIdx = args.indexOf('--notes');
const notesFileIdx = args.indexOf('--notes-file');
let notes = notesIdx >= 0 ? String(args[notesIdx + 1] || '').trim() : '';
if (!notes && notesFileIdx >= 0 && fs.existsSync(args[notesFileIdx + 1])) {
  notes = fs.readFileSync(args[notesFileIdx + 1], 'utf8').trim();
}
if (!notes) {
  const oldNote = path.join(root, 'releases', 'notes', `${oldVersion}.md`);
  notes = fs.existsSync(oldNote)
    ? '体验优化与问题修复'
    : '云屿记账首个版本：快记为主、树为回顾的家庭开销与医疗照护记账';
}
fs.mkdirSync(path.join(root, 'releases', 'notes'), { recursive: true });
fs.writeFileSync(path.join(root, 'releases', 'notes', `${version}.md`), notes + '\n', 'utf8');

console.log(`版本: ${oldVersion} → ${version}（versionCode ${oldCode} → ${newCode}）`);
console.log('已同步: package.json / android/app/build.gradle / 云屿记账.html / web/index.html / releases/notes/' + version + '.md');
console.log(`下一步：git add -A && git commit -m "release: v${version}" && git tag v${version} && git push origin main --tags`);

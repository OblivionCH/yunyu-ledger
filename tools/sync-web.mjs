/* 把根目录的单文件成品 云屿记账.html 同步为 web/index.html（APK 打包用的 webDir） */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const src = path.join(root, '云屿记账.html');
const web = path.join(root, 'web');
fs.mkdirSync(web, { recursive: true });
fs.copyFileSync(src, path.join(web, 'index.html'));
const html = fs.readFileSync(src, 'utf8');
const m = html.match(/const APP_VERSION='([^']+)'/);
console.log(`web/index.html 已同步（${(html.length / 1024).toFixed(1)} KB，APP_VERSION=${m ? m[1] : '?'}）`);

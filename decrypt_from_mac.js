#!/usr/bin/env node
'use strict';
// 纯从 Mac 版安装包解密素材：密钥来自 Mac 版自身 assetkey.js + app.asar.unpacked/assets/k.bin
// 不读取任何旧 APK 的内容。
const fs = require('fs');
const path = require('path');

const BASE = '/Users/coolsmile/WorkBuddy/spaces/2026_11_17_11-24-40/小黑桌宠移植';
const APP = path.join(BASE, 'source');
const UN = '/Applications/小黑桌宠.app/Contents/Resources/app.asar.unpacked';
const OUT = path.join(BASE, 'fresh', 'assets');
const key = require(path.join(APP, 'assetkey.js'));

const ck = key.codeKey(APP);
console.log('codeKey =', ck.toString('hex'));
const master = key.unwrap(ck, fs.readFileSync(path.join(UN, 'assets/k.bin')));
if (!master) throw new Error('codeKey mismatch');
console.log('master  =', master.toString('hex'));

function walk(dir, acc) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walk(p, acc);
    else if (e.isFile()) acc.push(p);
  }
  return acc;
}

let ok = 0, skip = 0, bad = 0;
const srcAssets = path.join(UN, 'assets');
const encDirs = key.ENC_DIRS.map(d => path.resolve(UN, d));
for (const p of walk(srcAssets, [])) {
  const rel = path.relative(srcAssets, p);
  if (!encDirs.some(d => p === d || p.startsWith(d + path.sep))) continue;
  if (!key.ENC_EXTS.some(x => p.toLowerCase().endsWith(x))) continue;
  const raw = fs.readFileSync(p);
  if (!key.isSealed(raw)) { skip++; continue; }
  const plain = key.openFile(master, null, raw);
  const dst = path.join(OUT, rel);
  fs.mkdirSync(path.dirname(dst), { recursive: true });
  fs.writeFileSync(dst, plain);
  ok++;
}

// 未加密的目录/文件（sound、tutorial、tray 等）直接复制
for (const name of fs.readdirSync(srcAssets)) {
  if (encDirs.some(d => path.resolve(srcAssets, name) === d)) continue;
  const src = path.join(srcAssets, name);
  const dst = path.join(OUT, name);
  fs.mkdirSync(path.dirname(dst), { recursive: true });
  fs.cpSync(src, dst, { recursive: true });
}

// asar 内的明文资源（JSON / 设置页背景图等）在 app.asar 里，不在 unpacked。
// 这些是渲染层必需的动画描述与配置，必须一并复制（Mac 版本身就带这些明文文件）。
const asarAssets = path.join(APP, 'assets');
for (const p of walk(asarAssets, [])) {
  const raw = fs.readFileSync(p);
  if (key.isSealed(raw)) continue; // 加密版本已由 unpacked 解出
  const rel = path.relative(asarAssets, p);
  const dst = path.join(OUT, rel);
  const existing = fs.existsSync(dst) ? fs.readFileSync(dst) : null;
  if (existing && existing.equals(raw)) continue;
  fs.mkdirSync(path.dirname(dst), { recursive: true });
  fs.writeFileSync(dst, raw);
}

console.log(`解密 ${ok} 个，未加密跳过 ${skip} 个，失败 ${bad} 个 -> ${OUT}`);

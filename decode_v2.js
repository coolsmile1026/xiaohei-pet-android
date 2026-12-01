#!/usr/bin/env node
'use strict';
// 通用 obfuscator 查表解码器：执行文件头的 TABLE + decoder + rotation IIFE，
// 还原每个索引对应的明文字符串。用于分析 Mac 版混淆 JS。
const fs = require('fs');
const vm = require('vm');
const path = require('path');

function extractFn(src, kw) {
  const i = src.indexOf(kw);
  if (i < 0) return null;
  const s = src.indexOf('{', i);
  let d = 0;
  for (let j = s; j < src.length; j++) {
    if (src[j] === '{') d++;
    else if (src[j] === '}') { d--; if (d === 0) return src.slice(i, j + 1); }
  }
  return null;
}

function decode(file) {
  const src = fs.readFileSync(file, 'utf8');
  const first = src.slice(0, src.indexOf(';') + 1);
  const dm = first.match(/=\s*(_0x[0-9a-f]+)/);
  if (!dm) return { err: 'no decoder alias' };
  const decName = dm[1];
  const rot = src.match(/\}\s*\(\s*(_0x[0-9a-f]+)\s*,\s*0x[0-9a-f]+\s*\)\s*\)\s*;/);
  if (!rot) return { err: 'no rotation iife' };
  const tableName = rot[1];
  const decFn = extractFn(src, 'function ' + decName);
  const tableFn = extractFn(src, 'function ' + tableName);
  if (!decFn || !tableFn) return { err: 'no fn', decFn: !!decFn, tableFn: !!tableFn };
  const iifeStart = src.indexOf('(function(');
  const rotEnd = rot.index + rot[0].length;
  const iife = src.slice(iifeStart, rotEnd);
  const sb = { console };
  vm.createContext(sb);
  vm.runInContext(tableFn + '\n' + decFn + '\n' + iife, sb, { timeout: 10000 });
  const arr = vm.runInContext(tableName + '()', sb);
  const dec = vm.runInContext(decName, sb);
  const offMatch = decFn.match(/-\s*(0x[0-9a-f]+)/);
  const off = offMatch ? parseInt(offMatch[1], 16) : 0;
  const map = {};
  const indexed = [];
  for (let k = 0; k < arr.length; k++) {
    let str;
    try { str = dec(k + off); } catch (e) { str = String(arr[k]); }
    const hex = '0x' + (k + off).toString(16);
    if (typeof str === 'string') map[hex] = str;
    indexed.push({ hex, str: typeof str === 'string' ? str : String(arr[k]) });
  }
  return { decName, tableName, off, len: arr.length, map, indexed };
}

const files = process.argv.slice(2);
for (const f of files) {
  const r = decode(f);
  console.log('=== ' + path.basename(f) + ' ===');
  if (r.err) { console.log('ERR', JSON.stringify(r)); continue; }
  console.log('decoder=' + r.decName, 'table=' + r.tableName, 'off=' + r.off.toString(16), 'len=' + r.len);
  // 打印所有可读字符串，index 升序
  for (const it of r.indexed) {
    if (typeof it.str === 'string' && it.str.length && /^[\x20-\x7e\u4e00-\u9fff]+$/.test(it.str)) {
      console.log(it.hex + ' = ' + it.str);
    }
  }
  // 同时输出替换后的文件到 /tmp，便于 grep key 消费
  let src = fs.readFileSync(f, 'utf8');
  // 迭代收集所有别名（X = 已知别名），形成闭包
  const aliases = new Set([r.decName]);
  let changed = true;
  while (changed) {
    changed = false;
    const rx = /(_0x[0-9a-f]+)\s*=\s*(_0x[0-9a-f]+)\b/g;
    let m;
    while ((m = rx.exec(src))) {
      if (aliases.has(m[2]) && !aliases.has(m[1])) { aliases.add(m[1]); changed = true; }
    }
  }
  // 逐个 alias 替换 alias(0xNNN)
  for (const a of aliases) {
    const rx = new RegExp(a.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '\\((0x[0-9a-f]+)\\)', 'g');
    src = src.replace(rx, (full, h) => {
      const key = '0x' + parseInt(h, 16).toString(16);
      return Object.prototype.hasOwnProperty.call(r.map, key) ? JSON.stringify(r.map[key]) : full;
    });
  }
  const out = '/tmp/dec_' + path.basename(f);
  fs.writeFileSync(out, src);
  console.log('WRITTEN ' + out);
}

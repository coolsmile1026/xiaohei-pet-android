#!/usr/bin/env python3
"""把 afconvert 生成的 WAVE_FORMAT_EXTENSIBLE（带 FLLR 填充块）重写为
标准 PCM WAV，避免 Android WebView 的 decodeAudioData 解析失败。
只改写容器，不改采样数据。"""
import os, struct, sys

def convert(path):
    d = open(path, 'rb').read()
    if d[:4] != b'RIFF' or d[8:12] != b'WAVE':
        return False
    i, fmt, data = 12, None, []
    while i + 8 <= len(d):
        cid = d[i:i+4]
        sz = struct.unpack('<I', d[i+4:i+8])[0]
        body = d[i+8:i+8+sz]
        if cid == b'fmt ':
            fmt = body
        elif cid == b'data':
            data.append(body)
        i += 8 + sz + (sz & 1)
    if fmt is None or not data:
        return False
    tag = struct.unpack('<H', fmt[0:2])[0]
    ch, rate = struct.unpack('<H', fmt[2:4])[0], struct.unpack('<I', fmt[4:8])[0]
    bits = struct.unpack('<H', fmt[14:16])[0]
    if tag == 0xFFFE and len(fmt) >= 26:
        # 扩展格式：真实格式在 subformat GUID 前两字节
        bits = struct.unpack('<H', fmt[18:20])[0] or bits
        tag = struct.unpack('<H', fmt[24:26])[0]
    if tag != 1:
        return False
    pcm = b''.join(data)
    block = ch * bits // 8
    out = (b'RIFF' + struct.pack('<I', 36 + len(pcm)) + b'WAVE'
           + b'fmt ' + struct.pack('<IHHIIHH', 16, 1, ch, rate,
                                   rate * block, block, bits)
           + b'data' + struct.pack('<I', len(pcm)) + pcm)
    open(path, 'wb').write(out)
    return True

root = sys.argv[1]
n = bad = 0
for dp, _, fs in os.walk(root):
    for f in fs:
        if f.lower().endswith('.wav'):
            p = os.path.join(dp, f)
            try:
                if convert(p):
                    n += 1
                else:
                    bad += 1
            except Exception as e:
                bad += 1
                print('fail', p, e)
print('converted', n, 'skipped/unsupported', bad)

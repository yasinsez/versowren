#!/usr/bin/env python3
"""Packs Open English WordNet into the small file read by engine/src/dict.rs.

Usage: make-dict.py <folder with the release's *.json files> <output file>
Source: https://github.com/globalwordnet/english-wordnet/releases (the plain "-json" download)
"""
import glob, json, os, re, struct, sys, zlib

src, out = sys.argv[1], sys.argv[2]
synsets, entries = {}, {}
for f in sorted(glob.glob(os.path.join(src, '*.json'))):
    name = os.path.basename(f)
    if name == 'frames.json': continue
    with open(f, encoding='utf-8') as h: (entries if name.startswith('entries-') else synsets).update(json.load(h))

POS = {'n': 'noun', 'v': 'verb', 'a': 'adjective', 's': 'adjective', 'r': 'adverb'}
clean = lambda s: re.sub(r'\s+', ' ', s if isinstance(s, str) else s.get('text', '')).strip()
lines, forms = {}, {}
for word, kinds in entries.items():
    key = word.lower()
    senses, ipa = [], ''
    order = {}
    for kind, e in kinds.items():
        p = e.get('pronunciation') or []
        ipa = ipa or next((x['value'] for x in p if x.get('variety') == 'US'), p[0]['value'] if p else '')
        for form in e.get('form', []): forms.setdefault(form.lower(), set()).add(key)
        order.setdefault(kind[0], []).extend(e.get('sense', []))
    # The kind of word with the most senses is usually the one meant.
    for kind, ss in sorted(order.items(), key=lambda x: -len(x[1])):
        for s in ss[:12]:
            y = synsets[s['synset']]
            ex = min((clean(x) for x in y.get('example', [])), key=lambda x: (not re.search(r'\b' + re.escape(word[:4]), x, re.I), len(x)), default='')
            syn = [m for m in y.get('members', []) if m.lower() != key][:6]
            senses.append('\x1f'.join([POS[kind], clean(y['definition'][0]), ex, '|'.join(syn)]))
    lines.setdefault(key, []).append(f'{key}\t{word}\t{ipa}\t' + '\x1e'.join(senses))
for form, bases in forms.items():
    for b in sorted(bases):
        if b != form: lines.setdefault(form, []).append(f'{form}\t={b}')

blocks, cur, first = [], [], None
def flush():
    if cur:
        c = zlib.compressobj(9, zlib.DEFLATED, -15)
        blocks.append((first.encode(), c.compress('\n'.join(cur).encode()) + c.flush()))
size = 0
for key in sorted(lines):
    if size > 48000: flush(); cur, size = [], 0
    if not cur: first = key
    for l in lines[key]: cur.append(l); size += len(l)
flush()
index, at = b'', 0
for k, d in blocks:
    index += struct.pack('<HII', len(k), at, len(d)) + k
    at += len(d)
with open(out, 'wb') as h: h.write(b'LMD1' + struct.pack('<II', len(blocks), len(index)) + index + b''.join(d for _, d in blocks))
print(len(entries), 'words,', len(blocks), 'blocks,', os.path.getsize(out), 'bytes')

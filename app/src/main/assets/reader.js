// Lays out one chapter as pages or a scroll, and reports to the app through `Host`.
// Positions are character offsets into the chapter's text, so they survive font and layout changes.
window.LM = (() => {
  const doc = document, root = doc.documentElement, body = doc.body;
  let S = {}, W = 0, H = 0, page = 0, pages = 1, nodes = [], total = 0, rtl = false, marks = [], anchor = 0, ready = false, auto = 0;
  // The place being read: the letter the reader or the voice last went to. A new layout shows it again but never changes it.
  let here = 0;

  function index() {
    nodes = []; total = 0;
    const w = doc.createTreeWalker(body, NodeFilter.SHOW_TEXT, { acceptNode: n => /^(STYLE|SCRIPT)$/.test(n.parentNode.nodeName) ? 2 : 1 });
    while (w.nextNode()) { const n = w.currentNode; if (n.length) { nodes.push([n, total]); total += n.length; } }
  }
  function at(o) { // node containing offset o
    let a = 0, b = nodes.length - 1;
    while (a < b) { const m = (a + b + 1) >> 1; nodes[m][1] <= o ? a = m : b = m - 1; }
    return a;
  }
  function range(s, e) {
    if (!nodes.length) return null;
    s = Math.max(0, Math.min(s, total)); e = Math.max(s, Math.min(e, total));
    const r = doc.createRange(), i = at(s), j = at(Math.max(s, e - 1));
    r.setStart(nodes[i][0], Math.min(s - nodes[i][1], nodes[i][0].length));
    r.setEnd(nodes[j][0], Math.min(e - nodes[j][1], nodes[j][0].length));
    return r;
  }
  function offsetOf(node, off) {
    if (node.nodeType !== 3) {
      const c = node.childNodes[off];
      const w = doc.createTreeWalker(body, NodeFilter.SHOW_TEXT);
      let first = null;
      while (w.nextNode()) { const n = w.currentNode; if (c ? (c === n || c.contains(n) || c.compareDocumentPosition(n) & 4) : node.compareDocumentPosition(n) & 4 && !node.contains(n)) { first = n; break; } }
      if (!first) return total;
      node = first; off = 0;
    }
    const e = nodes.find(n => n[0] === node);
    return e ? e[1] + off : 0;
  }
  const text = (s, e) => { const r = range(s, e); return r ? r.toString() : ''; };

  // Page number (paged) or absolute top (scroll) for the character at o.
  function key(o) {
    for (let k = o; k < Math.min(total, o + 400); k++) {
      const r = range(k, k + 1); if (!r) break;
      const q = r.getClientRects();
      for (const c of q) if (c.height > 0 && (c.width > 0 || q.length === 1)) return S.paged ? pageAt(rtl ? c.right : c.left) : c.bottom + scrollY;
    }
    return null;
  }
  const pageAt = x => Math.max(0, rtl ? Math.floor((W - x) / W + page + 0.001) : Math.floor(x / W + page + 0.001));
  function firstVisible() {
    const want = S.paged ? page : scrollY + S.margin + 2;
    let a = 0, b = total;
    while (a < b) { const m = (a + b) >> 1, k = key(m); if (k === null || k >= want) b = m; else a = m + 1; }
    return Math.min(a, Math.max(0, total - 1));
  }

  function css() {
    const m = S.margin, c = S.columns, col = (W - 2 * m * c) / c;
    const p = S.publisher;
    const ink = p && S.light ? '' : `*{color:inherit!important;background-color:transparent!important;border-color:currentColor!important}`;
    return `
    ${S.size ? `html{font-size:${S.size}px!important}` : ''}
    html{background:${S.bg}!important;color:${S.fg}!important;margin:0!important;padding:0!important;${S.paged ? 'height:100%;overflow:hidden!important' : 'overflow-x:hidden!important'}}
    ${ink}
    a:any-link{color:${S.accent}!important;text-decoration:none}
    body{box-sizing:border-box!important;border:0!important;max-width:none!important;min-width:0!important;overflow:visible!important;position:static!important;float:none!important;
      overflow-wrap:break-word;-webkit-text-size-adjust:none;
      ${S.paged ? `margin:0!important;width:${W}px!important;height:${H}px!important;padding:${S.top}px ${m}px ${S.bottom}px!important;column-width:${col}px;column-gap:${2 * m}px;column-fill:auto;will-change:transform`
        : `margin:0 auto!important;width:auto!important;height:auto!important;padding:${S.top}px ${m}px ${S.bottom + 60}px!important`}}
    ${p ? '' : `
    body,body p,body div,body li,body blockquote,body td,body span,body a,body dd,body dt{font-family:${S.font}!important;line-height:${S.line}!important;letter-spacing:${S.spacing}em!important}
    body h1,body h2,body h3,body h4,body h5,body h6{font-family:${S.font}!important;line-height:1.25!important;text-align:start;margin:1.2em 0 .7em!important;break-after:avoid}
    body h1 *,body h2 *,body h3 *,body h4 *,body h5 *,body h6 *{line-height:inherit!important}
    body{font-size:1rem!important}
    body p{text-align:${S.align};margin:0 0 ${S.gap}em!important;text-indent:${S.indent}em}
    h1+p,h2+p,h3+p,h4+p,hr+p{text-indent:0!important}`}
    ${S.bold ? 'body,body *{font-weight:600!important}' : ''}
    body *{hyphens:${S.hyphens ? 'auto' : 'manual'}}
    p{orphans:2;widows:2}
    img,svg,video{max-width:100%!important;max-height:${H - S.top - S.bottom - 8}px!important;object-fit:contain;break-inside:avoid}
    img{height:auto;${S.dim ? 'filter:brightness(.8);' : ''}}
    pre,code{white-space:pre-wrap!important;font-family:monospace!important}
    table{max-width:100%;border-collapse:collapse}td,th{padding:.2em .5em;vertical-align:top}
    blockquote{margin:1em 1.2em!important}
    ::selection{background:${S.accent}55}
    ::highlight(m0){background:#f5cf5a77}::highlight(m1){background:#7ecb8f77}::highlight(m2){background:#7db7ee77}::highlight(m3){background:#f0958f77}
    ::highlight(m4){text-decoration:underline 2px ${S.accent}}
    ::highlight(word){text-decoration:underline dotted 2px ${S.accent}}
    ::highlight(tts){background:${S.accent}44}::highlight(find){background:#ff9d3b99}`;
  }

  function layout(keep) {
    ready = false; clearTimeout(timer); timer = 0;
    W = S.width; H = S.height; // innerHeight is unreliable here: it changes with overflow zoom
    let st = doc.getElementById('lm-style');
    if (!st) { st = doc.createElement('style'); st.id = 'lm-style'; (doc.head || root).appendChild(st); }
    st.textContent = css();
    rtl = getComputedStyle(body).direction === 'rtl';
    body.style.transition = 'none'; body.style.transform = 'none'; page = 0;
    pages = S.paged ? Math.max(1, Math.ceil((body.scrollWidth - 2) / W)) : 1;
    ready = true;
    goto(keep, false);
  }
  function show(anim) {
    body.style.transition = anim && S.animate ? 'transform .22s ease-out' : 'none';
    body.style.transform = `translate3d(${(rtl ? 1 : -1) * page * W}px,0,0)`;
  }
  // Measuring must not see a half-finished page animation.
  function settle() { body.style.transition = 'none'; void body.offsetWidth; }
  // `to` is the letter gone to, if it is known more exactly than by the top of the page; `moved` tells reading from a new layout.
  function report(moved = true, to = -1) {
    clearTimeout(timer); timer = 0;
    if (!ready) return;
    settle();
    anchor = page === 0 && S.paged || !S.paged && scrollY < 5 ? 0 : firstVisible();
    if (moved || to >= 0) here = Math.min(to >= 0 ? to : anchor, total);
    let p = page, n = pages;
    if (!S.paged) { n = Math.max(1, Math.round(root.scrollHeight / H)); p = Math.min(n - 1, Math.round(scrollY / H)); }
    const end = S.paged ? page >= pages - 1 : scrollY + H >= root.scrollHeight - 4;
    Host.position(here, anchor, p, n, total, end, moved);
  }
  let timer = 0, put = -1, sized = 0;
  const later = ms => { clearTimeout(timer); timer = setTimeout(report, ms); };

  function goto(o, moved = true) {
    if (o < 0) { if (S.paged) { page = pages - 1; show(false); } else scroll(root.scrollHeight); return report(true); }
    if (S.paged) { settle(); const k = o <= 0 ? 0 : key(o); page = Math.min(pages - 1, k === null ? pages - 1 : k); show(false); }
    else { const k = o <= 0 ? null : key(o); scroll(k === null ? 0 : k - S.top - S.line * 20); }
    report(moved, o);
  }
  function scroll(y) { scrollTo(0, y); put = scrollY; } // a scroll made here is not the reader's
  function gotoId(id) {
    const e = doc.getElementById(id) || doc.getElementsByName(id)[0];
    if (!e) return goto(0);
    if (S.paged) { settle(); let r = e.getClientRects()[0] || (e.nextElementSibling || e.parentElement).getBoundingClientRect(); page = Math.min(pages - 1, pageAt((rtl ? r.right : r.left) + 1)); show(false); }
    else scroll(e.getBoundingClientRect().top + scrollY - S.top);
    report();
  }
  function turn(d) {
    clearSel(); following = false;
    if (S.paged) {
      if (page + d < 0) return Host.edge(-1);
      if (page + d >= pages) return Host.edge(1);
      page += d; show(true); later(S.animate ? 240 : 30);
    } else {
      if (d < 0 && scrollY < 4) return Host.edge(-1);
      if (d > 0 && scrollY + H >= root.scrollHeight - 4) return Host.edge(1);
      scrollBy({ top: d * (H - S.top - S.bottom - 30), behavior: S.animate ? 'smooth' : 'auto' });
    }
  }

  // ---- highlights (painted without touching the document) ----
  const hl = (name, rs) => { if (window.CSS && CSS.highlights) rs.length ? CSS.highlights.set(name, new Highlight(...rs)) : CSS.highlights.delete(name); };
  function setMarks(m) {
    marks = m;
    for (let c = 0; c < 5; c++) hl('m' + c, m.filter(x => x.color === c).map(x => range(x.start, x.end)).filter(Boolean));
  }
  function visible(s) { const k = key(s); return k !== null && (S.paged ? k === page : k > scrollY + S.top && k < scrollY + H - S.bottom); }
  function speakAt(s, e) {
    if (s < 0) return hl('tts', []);
    const r = range(s, e); hl('tts', r ? [r] : []);
    settle();
    if (visible(s)) report(true, s); else goto(s);
    following = true;
  }
  // The voice has reached letter k of the sentence at s: turn the page when that word is on the next one.
  let following = false;
  function follow(s, k) {
    let o = s;
    for (let i = at(s); i < nodes.length && k >= 0; i++) for (let c = Math.max(0, s - nodes[i][1]); c < nodes[i][0].length; c++) if (nodes[i][0].data[c] !== '\u00ad' && k-- === 0) { o = nodes[i][1] + c; break; }
    settle();
    const v = visible(o);
    if (!v && following) goto(o);       // but leave the reader alone after browsing elsewhere
    following = v || following;
  }
  function find(q, nth) {
    // Match on whitespace-collapsed text, as the search index does, then map back to real offsets.
    const fold = c => c === 'İ' || c === 'ı' ? 'i' : [...c.toLowerCase()][0] || c;
    const map = []; let s = '', sp = true, prev = null;
    for (const [n, o] of nodes) {
      const bl = blockOf(n); if (prev && bl !== prev && !sp) { s += ' '; map.push(o); sp = true; } prev = bl;
      // Whole characters, which may be two units long; the last unit of each maps to its end.
      for (let i = 0, c; i < n.length; i += c.length) { c = String.fromCodePoint(n.data.codePointAt(i)); if (c === '\u00ad') continue; if (/\s/.test(c)) { if (!sp) { s += ' '; map.push(o + i); sp = true; } } else { const f = fold(c); s += f; for (let u = 1; u < f.length; u++) map.push(o + i); map.push(o + i + (f.length > 1 ? c.length - 1 : 0)); sp = false; } }
    }
    const k = [...q.replace(/\u00ad/g, '').trim().replace(/\s+/g, ' ')].map(fold).join('');
    let i = -1, from = 0;
    for (let c = 0; c <= nth; c++) { const f = s.indexOf(k, from); if (f < 0) break; i = f; from = f + k.length; }
    if (i < 0) return goto(0);
    const a = map[i], b = map[i + k.length - 1] + 1, r = range(a, b);
    goto(a); hl('find', r ? [r] : []);
    setTimeout(() => hl('find', []), 4000);
  }
  function blockOf(n) { let p = n.parentNode; while (p !== body && p.parentNode && getComputedStyle(p).display.startsWith('inline')) p = p.parentNode; return p; }

  function sentences() {
    const out = []; let s = '', start = 0, prev = null;
    const flush = () => {
      s = s.replace(/\s/g, ' '); // line breaks in the file are not sentence ends
      const seg = window.Intl && Intl.Segmenter ? [...new Intl.Segmenter(root.lang || undefined, { granularity: 'sentence' }).segment(s)].map(x => [x.index, x.segment]) : [[0, s]];
      for (const [i, t] of seg) for (let k = 0, e; k < t.length; k = e) { e = k + 1500; if (e < t.length) { const w = t.lastIndexOf(' ', e - 1); if (w > k) e = w + 1; } const u = t.slice(k, e); if (/[\p{L}\p{N}]/u.test(u)) out.push([start + i + k, start + i + k + u.length, u.replace(/\u00ad/g, '')]); }
      s = '';
    };
    for (const [n, o] of nodes) { const b = blockOf(n); if (b !== prev) { flush(); start = o; prev = b; } s += n.data; }
    flush();
    return out;
  }

  // What to read aloud from the place being read. A sentence that began on the page before is read from the top of this page,
  // because going back to its first word would turn the page back.
  function speech() {
    if (timer) report();
    const list = sentences(); let from = here;
    const i = list.findIndex(x => x[0] < from && x[1] > from);
    if (i >= 0) {
      const [a, b] = list[i], w = text(a, b), letter = /[\p{L}\p{N}\u00ad]/u;
      if (letter.test(w[from - a - 1]) && letter.test(w[from - a])) { const k = w.slice(from - a, from - a + 40).search(/\s/); if (k > 0) from += k + 1; } // not from the middle of a word
      if (from < b) list.splice(i, 1, ...[[a, from], [from, b]].map(([s, e]) => [s, e, w.slice(s - a, e - a).replace(/\s/g, ' ').replace(/\u00ad/g, '')]).filter(x => /[\p{L}\p{N}]/u.test(x[2])));
    }
    return { from, list };
  }

  // The chapter's text, block by block, with where each block starts.
  function blocks() {
    const out = []; let prev = null;
    for (const [n, o] of nodes) { const b = blockOf(n); if (b !== prev) { out.push([o, '']); prev = b; } out[out.length - 1][1] += n.data; }
    return out;
  }

  // ---- selection ----
  let selTimer = 0;
  function selection() {
    const s = getSelection();
    if (!s || s.isCollapsed || !s.toString().trim()) return Host.selection('', 0, 0, 0, 0);
    const r = s.getRangeAt(0), b = r.getBoundingClientRect();
    Host.selection(s.toString(), offsetOf(r.startContainer, r.startOffset), offsetOf(r.endContainer, r.endOffset), b.top / H, b.bottom / H);
  }
  function clearSel() { const s = getSelection(); if (s && !s.isCollapsed) s.removeAllRanges(); }
  doc.addEventListener('selectionchange', () => { clearTimeout(selTimer); selTimer = setTimeout(selection, 250); });

  // ---- touch ----
  let x0 = 0, y0 = 0, t0 = 0, multi = false, hadSel = false, touch = false, mouse = false, tapTimer = 0;
  addEventListener('touchstart', e => { touch = true; mouse = false; multi = e.touches.length > 1; x0 = e.touches[0].clientX; y0 = e.touches[0].clientY; t0 = Date.now(); hadSel = !getSelection().isCollapsed; }, { passive: true });
  addEventListener('touchmove', e => { if (e.touches.length > 1) multi = true; if (S.paged && getSelection().isCollapsed && e.cancelable) e.preventDefault(); }, { passive: false });
  addEventListener('touchend', e => {
    const c = e.changedTouches[0], dx = c.clientX - x0, dy = c.clientY - y0;
    if (multi || hadSel || !getSelection().isCollapsed || Date.now() - t0 > 900) return;
    if (x0 < 36 && Math.abs(dy) > 30 && S.edge) return;
    if (S.paged && Math.abs(dx) > 36 && Math.abs(dx) > Math.abs(dy) * 1.3) turn((dx < 0) !== rtl ? 1 : -1);
    else if (S.paged && dy > 90 && Math.abs(dx) < 50) Host.pull();
    else if (!S.paged && Math.abs(dy) > 60) { if (dy < 0 && scrollY + H >= root.scrollHeight - 4) Host.edge(1); else if (dy > 0 && scrollY < 2) Host.edge(-1); }
  }, { passive: true });
  addEventListener('scroll', () => { if (S.paged) { if (scrollX || scrollY) scrollTo(0, 0); return; }
    if (Math.abs(scrollY - put) < 2 || Date.now() - sized < 300) return; // moved by a new layout or by resizing
    put = -1; later(150); }, { passive: true });
  addEventListener('resize', () => { sized = Date.now(); });

  function noteText(el) {
    let e = el;
    // A bare anchor or number marks the note; the text is in the block around it.
    while (e && e !== e.ownerDocument.body && e.textContent.trim().length < 12 && e.parentElement) { if (!e.textContent.trim() && e.nextElementSibling) { e = e.nextElementSibling; continue; } if (e.parentElement === e.ownerDocument.body) { const n = e.nextElementSibling; return (e.textContent + ' ' + (n ? n.textContent : '')).trim(); } e = e.parentElement; }
    return e ? e.textContent.trim() : '';
  }
  async function link(a) {
    const type = (a.getAttribute('epub:type') || '') + ' ' + (a.getAttribute('role') || '');
    const href = a.getAttribute('href') || '', label = a.textContent.trim();
    if (a.title && href === '#') return Host.note(a.title, '');
    const url = new URL(a.href, location.href), id = decodeURIComponent(url.hash.slice(1));
    const looks = /noteref/.test(type) || (id && (/^[\[(]?[\d*†‡]{1,4}[\])]?$/.test(label)) && (a.querySelector('sup') || a.closest('sup') || /^[\[(*†‡]/.test(label)));
    if (looks && id && url.origin === location.origin) {
      try {
        const d = url.pathname === location.pathname ? doc : new DOMParser().parseFromString(await (await fetch(url.pathname)).text(), 'text/html');
        const t = d.getElementById(id) && noteText(d.getElementById(id));
        if (t && t.length < 4000) return Host.note(t, url.href);
      } catch (_) {}
    }
    Host.link(url.href);
  }
  // A mouse drag or double click ends in a click as well, which must not undo the selection it just made.
  addEventListener('mousedown', e => { if (touch || e.button) return; mouse = true; hadSel = !getSelection().isCollapsed; clearTimeout(tapTimer); }, true);
  addEventListener('click', e => {
    if (mouse && !getSelection().isCollapsed) return e.preventDefault();
    const a = e.target.closest && e.target.closest('a[href]');
    if (a) { e.preventDefault(); return link(a); }
    if (!getSelection().isCollapsed || hadSel) return clearSel();
    const c = doc.caretRangeFromPoint(e.clientX, e.clientY);
    if (c && c.startContainer.nodeType === 3) { const o = offsetOf(c.startContainer, c.startOffset), m = marks.find(m => o >= m.start && o <= m.end); if (m) { const b = range(m.start, m.end).getClientRects(); for (const r of b) if (e.clientX >= r.left - 4 && e.clientX <= r.right + 4 && e.clientY >= r.top - 4 && e.clientY <= r.bottom + 4) return Host.mark(m.id); } }
    const fx = e.clientX / W, i = e.target.closest && e.target.closest('img,svg');
    if (i && fx > .3 && fx < .7) { const g = i.tagName.toLowerCase() === 'img' ? i : i.querySelector('image'); const u = g && (g.currentSrc || g.src || g.getAttribute('href') || g.getAttribute('xlink:href')); if (typeof u === 'string' && u && i.getBoundingClientRect().width > 90) return Host.image(new URL(u, location.href).href); }
    const tap = () => Host.tap(fx, e.clientY / H);
    if (!mouse) return tap();
    if (e.detail > 1) return;
    // On text, wait to see whether this is the first half of a double click.
    let over = false;
    if (c && c.startContainer.nodeType === 3) { const r = doc.createRange(); r.selectNodeContents(c.startContainer); over = [...r.getClientRects()].some(q => e.clientX >= q.left && e.clientX <= q.right && e.clientY >= q.top && e.clientY <= q.bottom); }
    if (over) tapTimer = setTimeout(tap, 350); else tap();
  });

  // ---- automatic scrolling ----
  let last = 0, carry = 0;
  function step(t) { if (!auto) return; if (last) { carry += (t - last) / 1000 * auto; const d = Math.floor(carry); if (d) { scrollBy(0, d); carry -= d; } } last = t; if (scrollY + H >= root.scrollHeight - 2) { auto = 0; return Host.edge(1); } requestAnimationFrame(step); }

  return {
    init(s, pos, m) {
      S = s; index();
      doc.querySelectorAll('meta[name=viewport]').forEach(e => e.remove());
      const vp = doc.createElement('meta'); vp.name = 'viewport'; vp.content = 'width=device-width,initial-scale=1,minimum-scale=1,maximum-scale=1'; (doc.head || root).appendChild(vp);
      if (S.lang && !root.lang) root.lang = S.lang;
      const go = () => { here = typeof pos === 'number' ? pos : 0; layout(here); setMarks(m); if (pos && pos.id) gotoId(pos.id); if (pos && pos.find) find(pos.find, pos.nth); Host.ready(); };
      const imgs = [...doc.images].filter(i => !i.complete).map(i => new Promise(r => { i.onload = i.onerror = r; }));
      Promise.race([Promise.all([...imgs, doc.fonts ? doc.fonts.ready : 0]), new Promise(r => setTimeout(r, 900))]).then(go);
    },
    style(s) { if (timer) report(); S = s; layout(here); setMarks(marks); if (doc.fonts) doc.fonts.ready.then(() => { if (ready) layout(here); }); },
    marks: setMarks, goto, gotoId, turn, find, speakAt, follow, clearSel, sentences: () => JSON.stringify(sentences()), speech: () => JSON.stringify(speech()), blocks: () => JSON.stringify(blocks()),
    words: l => hl('word', l.map(x => range(x[0], x[1])).filter(Boolean)),
    state: () => ({ page, pages, anchor, here, total }),
    snippet: () => text(anchor, anchor + 140).replace(/\s+/g, ' ').trim(),
    auto(v) { auto = v; last = 0; if (v) requestAnimationFrame(step); },
    turnPageTo(p) { if (S.paged) { page = Math.max(0, Math.min(pages - 1, p)); show(false); report(); } },
  };
})();

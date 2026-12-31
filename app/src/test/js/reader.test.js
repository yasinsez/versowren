// Runs assets/reader.js on a small stand-in for a page: one <p> per string, 20 letters to a line.
// Run with: node --test app/src/test/js/reader.test.js
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const code = readFileSync(new URL('../../main/assets/reader.js', import.meta.url), 'utf8');

async function open(paragraphs) {
  const el = name => ({ nodeName: name, nodeType: 1, style: {}, appendChild() {}, remove() {} });
  const root = el('HTML'), body = el('BODY'), painted = {};
  Object.assign(body, { offsetWidth: 400, scrollWidth: 400 }); body.parentNode = root;
  const texts = paragraphs.map(data => ({ nodeType: 3, data, length: data.length, parentNode: Object.assign(el('P'), { parentNode: body }) }));
  const document = {
    documentElement: root, body, head: el('HEAD'), images: [], querySelectorAll: () => [], getElementById: () => null, createElement: n => el(n.toUpperCase()), addEventListener() {},
    createTreeWalker: () => { let i = -1; return { nextNode() { return ++i < texts.length; }, get currentNode() { return texts[i]; } }; },
    createRange: () => ({
      setStart(n, o) { this.a = [n, o]; }, setEnd(n, o) { this.b = [n, o]; },
      toString() { const i = texts.indexOf(this.a[0]), j = texts.indexOf(this.b[0]); return texts.slice(i, j + 1).map((t, k) => t.data.slice(k ? 0 : this.a[1], k === j - i ? this.b[1] : undefined)).join(''); },
      getClientRects() { const x = (this.a[1] % 20) * 10; return [{ left: x, right: x + 10, top: 0, bottom: 20, width: 10, height: 20 }]; },
    }),
  };
  let ready; const done = new Promise(r => { ready = r; });
  const w = { document, NodeFilter: { SHOW_TEXT: 4 }, Host: { ready: () => ready(), position() {} }, Highlight: class { constructor(...r) { this.ranges = r; } }, CSS: { highlights: { set: (n, h) => { painted[n] = h.ranges.map(String); }, delete: n => { delete painted[n]; } } },
    getComputedStyle: e => ({ direction: 'ltr', display: e.nodeName === 'P' ? 'block' : 'inline' }), addEventListener() {}, scrollTo() {}, scrollX: 0, scrollY: 0, setTimeout: (f, ms) => { const t = setTimeout(f, ms); t.unref?.(); return t; }, clearTimeout };
  w.window = w;
  vm.runInNewContext(code, w);
  const keep = setInterval(() => {}, 50);
  w.LM.init({ paged: true, width: 400, height: 600, margin: 10, columns: 1, top: 10, bottom: 10, size: 18, line: 1.5 }, 0, []);
  await done; clearInterval(keep);
  return { LM: w.LM, painted };
}
/** What is highlighted after going to a search result. A plain search is tried first, to show that the stand-in page works. */
const found = async (text, q) => {
  const { LM, painted } = await open(['A  plain line', text]);
  LM.find('a plain', 0); assert.equal(painted.find?.[0], 'A  plain');
  LM.find('no such text', 0); delete painted.find;
  LM.find(q, 0); return painted.find?.[0];
};

// The engine's search finds both of these, so tapping the result must lead to the whole match.
test('a search result with an emoji is found on the page', async () => assert.equal(await found('Well done 🎉 everyone', 'done 🎉 every'), 'done 🎉 every'));
test('a search result in a script outside the basic plane is found', async () => assert.equal(await found('He wrote 𝒳 here', '𝒳'), '𝒳'));

// The voice is given at most 1500 letters at a time.
test('long sentences are not cut in the middle of a word', async () => {
  const { LM } = await open(['reading '.repeat(400).trim() + '.']);
  const parts = JSON.parse(LM.sentences()).map(x => x[2]);
  assert.ok(parts.length > 1);
  for (const p of parts.slice(0, -1)) assert.match(p, /reading\s*$/);
});

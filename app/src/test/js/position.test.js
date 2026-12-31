// The place being read, as assets/reader.js reports it, on a stand-in page that holds a fixed number of letters.
// Run with: node --test app/src/test/js/position.test.js
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const code = readFileSync(new URL('../../main/assets/reader.js', import.meta.url), 'utf8');
const W = 400;

/** `size.letters` is how many letters fit on a page; change it and call `style()` for another font size or window. */
async function open(paragraphs, letters, at) {
  const size = { letters }, said = [], el = name => ({ nodeName: name, nodeType: 1, style: {}, appendChild() {}, remove() {} });
  const root = el('HTML'), body = el('BODY'); body.parentNode = root;
  const texts = paragraphs.map(data => ({ nodeType: 3, data, length: data.length, parentNode: Object.assign(el('P'), { parentNode: body }) }));
  const starts = []; let n = 0; for (const t of texts) { starts.push(n); n += t.length; }
  Object.defineProperty(body, 'scrollWidth', { get: () => Math.ceil(n / size.letters) * W });
  const shift = () => Number(/translate3d\((-?\d+)/.exec(body.style.transform)?.[1] ?? 0);
  const document = {
    documentElement: root, body, head: el('HEAD'), images: [], querySelectorAll: () => [], getElementById: () => null, createElement: x => el(x.toUpperCase()), addEventListener() {},
    createTreeWalker: () => { let i = -1; return { nextNode() { return ++i < texts.length; }, get currentNode() { return texts[i]; } }; },
    createRange: () => ({
      setStart(t, o) { this.a = [t, o]; }, setEnd(t, o) { this.b = [t, o]; },
      toString() { const i = texts.indexOf(this.a[0]), j = texts.indexOf(this.b[0]); return texts.slice(i, j + 1).map((t, k) => t.data.slice(k ? 0 : this.a[1], k === j - i ? this.b[1] : undefined)).join(''); },
      getClientRects() { const o = starts[texts.indexOf(this.a[0])] + this.a[1], x = Math.floor(o / size.letters) * W + shift() + 5; return [{ left: x, right: x + 1, top: 0, bottom: 20, width: 1, height: 20 }]; },
    }),
  };
  let ready; const done = new Promise(r => { ready = r; });
  const w = { document, NodeFilter: { SHOW_TEXT: 4 }, Host: { ready: () => ready(), edge() {}, position: (o, top, page, pages, total, end, moved) => said.push({ o, top, page, moved }) }, Highlight: class {}, CSS: { highlights: { set() {}, delete() {} } }, Intl,
    getComputedStyle: e => ({ direction: 'ltr', display: e.nodeName === 'P' ? 'block' : 'inline' }), getSelection: () => null, addEventListener() {}, scrollTo() {}, scrollX: 0, scrollY: 0, setTimeout, clearTimeout };
  w.window = w;
  vm.runInNewContext(code, w);
  const S = { paged: true, width: W, height: 600, margin: 10, columns: 1, top: 10, bottom: 10, size: 18, line: 1.5 };
  w.LM.init(S, at, []);
  await done;
  return { LM: w.LM, size, said, last: () => said.at(-1), style: () => w.LM.style(S), speech: () => JSON.parse(w.LM.speech()) };
}
const wait = ms => new Promise(r => setTimeout(r, ms));
// 40 sentences of 50 letters each.
const book = [Array.from({ length: 40 }, (_, i) => `Sentence ${String(i).padStart(2, '0')} is about boats on the long old river. `).join('')];
const each = 50;

test('the stand-in text is as long as the tests assume', () => assert.equal(book[0].length, 40 * each));

test('opening a book and changing the layout is not reading, and does not move the place', async () => {
  const p = await open(book, 300, 725);
  assert.deepEqual([p.last().o, p.last().top, p.last().moved], [725, 600, false]);
  for (const n of [1000, 170, 640, 300]) { p.size.letters = n; p.style(); assert.deepEqual([p.last().o, p.last().moved], [725, false]); }
  assert.equal(p.last().page, 2);
});
test('turning a page is reading, and the place is the top of that page', async () => {
  const p = await open(book, 300, 725);
  p.LM.turn(1); await wait(60);
  assert.deepEqual([p.last().o, p.last().page, p.last().moved], [900, 3, true]);
});
test('a page turn still being shown is not lost when the layout changes', async () => {
  const p = await open(book, 300, 0);
  p.LM.turn(1); p.size.letters = 170; p.style();
  assert.ok(p.said.some(x => x.moved)); assert.ok(p.last().o > 0);
});
test('a place from another device is shown without counting as reading', async () => {
  const p = await open(book, 300, 0);
  p.LM.goto(1234, false);
  assert.deepEqual([p.last().o, p.last().page, p.last().moved], [1234, 4, false]);
  p.LM.goto(50); assert.equal(p.last().moved, true);
});
test('the place follows the voice within a page', async () => {
  const p = await open(book, 1000, 0);
  p.LM.speakAt(450, 500);
  assert.deepEqual([p.last().o, p.last().top, p.last().moved], [450, 0, true]);
  assert.equal(p.speech().from, 450); // and listening goes on from there
});
test('listening starts at the top of the page, not on the page before', async () => {
  const p = await open(book, 330, 0); // the second page starts inside a sentence
  p.LM.turn(1); await wait(60);
  const { from, list } = p.speech(), first = list.find(x => x[1] > from);
  assert.ok(first[0] >= 330, `begins at ${first[0]}`);
  assert.ok(first[0] < 350);
  p.LM.speakAt(first[0], first[1]);
  assert.equal(p.last().page, 1);
  assert.equal(list.map(x => x[2]).join('').replace(/\s/g, ''), book[0].replace(/\s/g, '')); // nothing is left out
});
test('listening does not start in the middle of a word', async () => {
  const p = await open(book, 330, 0); p.LM.turn(1); await wait(60);
  const { from } = p.speech(); assert.doesNotMatch(book[0].slice(from - 1, from + 1), /\w\w/);
});

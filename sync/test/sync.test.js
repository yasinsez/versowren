// Runs the real Worker and a local D1 with the real client code from the Rust engine.
import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { spawn, execFileSync } from 'node:child_process';
import { createInterface } from 'node:readline';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const root = new URL('..', import.meta.url).pathname, PORT = 8799, URL_ = `http://127.0.0.1:${PORT}`;
const wrangler = join(root, 'node_modules/.bin/wrangler');
const dir = mkdtempSync(join(tmpdir(), 'leafmark-sync-'));
let server, engine, lines;

const call = async r => {
  engine.stdin.write(JSON.stringify(r) + '\n');
  const o = JSON.parse((await lines.next()).value);
  if (o.error) throw new Error(o.error);
  return o.ok;
};
const http = (path, token, body, method = 'POST') => fetch(URL_ + path, { method, headers: token ? { authorization: `Bearer ${token}` } : {}, body: body && (typeof body === 'string' ? body : JSON.stringify(body)) });

before(async () => {
  execFileSync(wrangler, ['d1', 'migrations', 'apply', 'leafmark', '--local', '--persist-to', dir], { cwd: root, stdio: 'pipe', env: { ...process.env, CI: '1' } });
  server = spawn(wrangler, ['dev', '--port', String(PORT), '--ip', '127.0.0.1', '--persist-to', dir, '--var', 'SIGNUP_PASSWORD:pw'], { cwd: root, stdio: 'ignore', detached: true });
  engine = spawn(join(root, '../engine/target/debug/leafmark-cli'), ['api'], { stdio: ['pipe', 'pipe', 'inherit'] });
  lines = createInterface({ input: engine.stdout })[Symbol.asyncIterator]();
  for (let i = 0; i < 100; i++) { try { if ((await fetch(URL_)).ok) return; } catch {} await new Promise(r => setTimeout(r, 200)); }
  throw new Error('worker did not start');
});
after(() => { try { process.kill(-server.pid); } catch {} engine.kill(); rmSync(dir, { recursive: true, force: true }); });

const key = r => r.k === 'book' ? 'b' + r.hash : 'm' + r.uid;
class Device {
  constructor(code) { this.code = code; this.state = ''; this.lib = new Map(); }
  put(r) { this.lib.set(key(r), { ...this.lib.get(key(r)), ...r }); }
  book(hash) { return this.lib.get('b' + hash); }
  async sync(onRequest = async () => {}) {
    const token = await call({ op: 'sync_token', code: this.code });
    let response = null, state = this.state, n = 0;
    for (;;) {
      const s = await call({ op: 'sync_step', code: this.code, state, local: [...this.lib.values()], response });
      s.apply.forEach(r => this.put(r));
      this.state = state = s.state;
      if (!s.request) return n;
      assert.ok(++n < 40, 'sync must settle');
      await onRequest(s.request, n);
      const r = await http('/v1/sync', token, s.request);
      assert.equal(r.status, 200, await r.clone().text());
      response = await r.text();
    }
  }
}
const vault = async () => { const code = await call({ op: 'sync_code' }); const token = await call({ op: 'sync_token', code }); assert.equal((await http('/v1/vault', token, { password: 'pw' })).status, 200); return { code, token }; };
const B = (hash, o = {}) => ({ k: 'book', hash, title: 'Title ' + hash, ...o });
const M = (uid, hash, o = {}) => ({ k: 'mark', uid, hash, kind: 1, text: 'quote', updated: 1, ...o });

test('progress, marks, additions and removals reach the other device', async () => {
  const { code } = await vault(), a = new Device(code), b = new Device(code);
  a.put(B('x', { opened: 10, chapter: 3, offset: 44, favorite: true, shelves: ['s1', 's2'] })); a.put(M('u1', 'x'));
  await a.sync();
  b.put(B('x')); await b.sync();
  assert.equal(b.book('x').chapter, 3); assert.equal(b.book('x').favorite, true); assert.ok(b.lib.has('mu1'));
  b.put({ ...b.book('x'), favorite: false, shelves: ['s2'], opened: 20, chapter: 5 }); b.put(M('u1', 'x', { deleted: true, updated: 2 }));
  await b.sync(); await a.sync();
  assert.deepEqual([a.book('x').favorite, a.book('x').shelves, a.book('x').chapter, a.lib.get('mu1').deleted], [false, ['s2'], 5, true]);
  assert.equal(await a.sync(), 1, 'nothing left to send');
});

test('a write that races another device is merged, not lost', async () => {
  const { code } = await vault(), a = new Device(code), b = new Device(code);
  a.put(B('r')); await a.sync(); b.put(B('r')); await b.sync();
  a.put({ ...a.book('r'), rating: 5 }); b.put({ ...b.book('r'), review: 'nice' });
  // b finishes a whole sync between a's pull and a's push.
  await a.sync(async (_, n) => { if (n === 2) await b.sync(); });
  await b.sync();
  for (const d of [a, b]) assert.deepEqual([d.book('r').rating, d.book('r').review], [5, 'nice']);
});

test('a book removed and added again gets its history back', async () => {
  const { code } = await vault(), a = new Device(code);
  a.put(B('d', { opened: 7, chapter: 9, favorite: true, rating: 4 })); a.put(M('dm', 'd')); await a.sync();
  a.lib.clear(); await a.sync();
  a.put(B('d')); await a.sync();
  assert.deepEqual([a.book('d').chapter, a.book('d').favorite, a.book('d').rating, a.lib.has('mdm')], [9, true, 4, true]);
});

test('large libraries page in both directions', async () => {
  const { code } = await vault(), a = new Device(code), b = new Device(code);
  for (let i = 0; i < 750; i++) { a.put(B('n' + i, { opened: i + 1, chapter: i })); b.put(B('n' + i)); }
  await a.sync(); await b.sync();
  for (let i = 0; i < 750; i++) assert.equal(b.book('n' + i).chapter, i);
});

test('the server sees no content and rejects strangers', async () => {
  const { code, token } = await vault(), a = new Device(code);
  a.put(B('secret-hash', { title: 'Private title', review: 'Private review' }));
  await a.sync(async q => { for (const w of ['secret-hash', 'Private', code.slice(0, 9)]) assert.ok(!q.includes(w)); });
  assert.equal((await http('/v1/sync', null, { since: 0, changes: [] })).status, 401);
  assert.equal((await http('/v1/sync', 'a'.repeat(64), { since: 0, changes: [] })).status, 403);
  assert.equal((await http('/v1/vault', 'b'.repeat(64), { password: 'guess' })).status, 403);
  const other = await vault();
  assert.deepEqual((await (await http('/v1/sync', other.token, { since: 0, changes: [] })).json()).records, []);
  for (const bad of ['{', '{}', { since: -1, changes: [] }, { since: 0, changes: [{ id: 'zz', base: 0, data: 'AA==' }] }, { since: 0, changes: [{ id: 'a'.repeat(32), base: 0, data: '<x>' }] }])
    assert.equal((await http('/v1/sync', token, bad)).status, 400);
  assert.equal((await http('/v1/vault', token, undefined, 'DELETE')).status, 200);
  assert.equal((await http('/v1/sync', token, { since: 0, changes: [] })).status, 403);
});

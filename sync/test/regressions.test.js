// Bugs that were found and fixed, one test each.
// Build the engine first (cd engine && cargo build), as for sync.test.js.
import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { spawn, execFileSync } from 'node:child_process';
import { createInterface } from 'node:readline';
import { createHash } from 'node:crypto';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const root = new URL('..', import.meta.url).pathname, PORT = 8798, URL_ = `http://127.0.0.1:${PORT}`;
const wrangler = join(root, 'node_modules/.bin/wrangler'), dir = mkdtempSync(join(tmpdir(), 'leafmark-sync-bugs-'));
const env = { ...process.env, CI: '1' };
let server, engine, lines;

const call = async r => {
  engine.stdin.write(JSON.stringify(r) + '\n');
  const o = JSON.parse((await lines.next()).value);
  if (o.error) throw new Error(o.error);
  return o.ok;
};
const post = (path, token, body) => fetch(URL_ + path, { method: 'POST', headers: { authorization: `Bearer ${token}` }, body: typeof body === 'string' ? body : JSON.stringify(body) });

before(async () => {
  execFileSync(wrangler, ['d1', 'migrations', 'apply', 'leafmark', '--local', '--persist-to', dir], { cwd: root, stdio: 'pipe', env });
  server = spawn(wrangler, ['dev', '--port', String(PORT), '--ip', '127.0.0.1', '--persist-to', dir, '--var', 'SIGNUP_PASSWORD:pw'], { cwd: root, stdio: 'ignore', detached: true });
  engine = spawn(join(root, '../engine/target/debug/leafmark-cli'), ['api'], { stdio: ['pipe', 'pipe', 'inherit'] });
  lines = createInterface({ input: engine.stdout })[Symbol.asyncIterator]();
  for (let i = 0; i < 100; i++) { try { if ((await fetch(URL_)).ok) return; } catch {} await new Promise(r => setTimeout(r, 200)); }
  throw new Error('worker did not start');
});
after(() => { try { process.kill(-server.pid); } catch {} engine.kill(); rmSync(dir, { recursive: true, force: true }); });

const vault = async () => { const code = await call({ op: 'sync_code' }), token = await call({ op: 'sync_token', code }); assert.equal((await post('/v1/vault', token, { password: 'pw' })).status, 200); return { code, token }; };

/** One whole sync of a device that holds a single book. Returns how many changes it sent. */
async function sync(d, { code, token }) {
  let response = null, state = d.state, sent = 0;
  for (let n = 0; n < 20; n++) {
    const s = await call({ op: 'sync_step', code, state, local: [d.book], response });
    for (const r of s.apply) d.book = { ...d.book, ...r };
    d.state = state = s.state;
    if (!s.request) return sent;
    sent += JSON.parse(s.request).changes.length;
    const r = await post('/v1/sync', token, s.request);
    assert.equal(r.status, 200, await r.clone().text());
    response = await r.text();
  }
  assert.fail('sync must settle');
}

test('devices with the same time and progress but another offset come to agree', async () => {
  const v = await vault(), at = offset => ({ state: '', book: { k: 'book', hash: 'h', title: 'T', opened: 5, progress: 0.5, chapter: 3, offset } });
  const a = at(10), b = at(90);
  for (let i = 0; i < 3; i++) { await sync(a, v); await sync(b, v); }
  assert.equal(a.book.offset, b.book.offset);
  assert.equal(await sync(a, v) + await sync(b, v), 0, 'devices that nobody touched have nothing to send');
});

test('a full vault still accepts changes to records it already has', async () => {
  const { token } = await vault(), id = createHash('sha256').update(token).digest('hex');
  execFileSync(wrangler, ['d1', 'execute', 'leafmark', '--local', '--persist-to', dir, '--command',
    `INSERT INTO records WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 50000) SELECT '${id}', printf('%032x', i), i, 'AA==' FROM n; UPDATE vaults SET seq = 50000 WHERE id = '${id}'`], { cwd: root, stdio: 'pipe', env });
  const r = await post('/v1/sync', token, { since: 50000, changes: [{ id: '1'.padStart(32, '0'), base: 1, data: 'BB==' }] });
  assert.equal(r.status, 200, await r.clone().text());
  assert.equal((await r.json()).records[0]?.data, 'BB==');
});

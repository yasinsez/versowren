// Versowren sync: stores encrypted records it cannot read.
// A write names the version it was based on and is ignored if the record has moved on;
// the newer version is in the same response, so the device merges and tries again.

const MAX_BODY = 1_500_000, MAX_DATA = 100_000, MAX_CHANGES = 200, MAX_RECORDS = 50_000, PAGE = 300;

const json = (body, status = 200) => Response.json(body, { status, headers: { 'cache-control': 'no-store', 'x-content-type-options': 'nosniff' } });
const fail = (status, error) => json({ error }, status);
const sha = async s => new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(s)));
const hex = b => [...b].map(x => x.toString(16).padStart(2, '0')).join('');

async function same(a, b) {
  const [x, y] = await Promise.all([sha(a), sha(b)]);
  return crypto.subtle.timingSafeEqual(x, y);
}

async function body(req) {
  if (Number(req.headers.get('content-length')) > MAX_BODY) return null;
  const t = await req.text();
  if (t.length > MAX_BODY) return null;
  try { return JSON.parse(t); } catch { return null; }
}

const valid = c => c && typeof c.id === 'string' && /^[0-9a-f]{32}$/.test(c.id) && Number.isSafeInteger(c.base) && c.base >= 0
  && typeof c.data === 'string' && c.data.length <= MAX_DATA && /^[A-Za-z0-9+/]+=*$/.test(c.data);

async function sync(db, vault, b) {
  const { since, changes } = b ?? {};
  if (!Number.isSafeInteger(since) || since < 0 || !Array.isArray(changes) || changes.length > MAX_CHANGES || !changes.every(valid)
    || new Set(changes.map(c => c.id)).size !== changes.length) return fail(400, 'Malformed request.');

  if (changes.length) {
    const { n, fresh } = await db.prepare(`SELECT (SELECT COUNT(*) FROM records WHERE vault = ?1) AS n,
      (SELECT COUNT(*) FROM json_each(?2) j WHERE NOT EXISTS (SELECT 1 FROM records WHERE vault = ?1 AND id = j.value)) AS fresh`).bind(vault, JSON.stringify(changes.map(c => c.id))).first();
    // A full vault still takes new versions of what it holds.
    if (fresh && n + fresh > MAX_RECORDS) return fail(413, 'This vault is full.');
    // A batch is one transaction, so sequence numbers are never shared or skipped over by a reader.
    await db.batch([
      db.prepare(`INSERT INTO records (vault, id, seq, data)
        SELECT v.id, j.value ->> 'id', v.seq + j.key + 1, j.value ->> 'data'
        FROM json_each(?2) j JOIN vaults v ON v.id = ?1 LEFT JOIN records r ON r.vault = v.id AND r.id = j.value ->> 'id'
        WHERE COALESCE(r.seq, 0) = j.value ->> 'base'
        ON CONFLICT (vault, id) DO UPDATE SET seq = excluded.seq, data = excluded.data`).bind(vault, JSON.stringify(changes)),
      db.prepare('UPDATE vaults SET seq = seq + ? WHERE id = ?').bind(changes.length, vault),
    ]);
  }
  const { results } = await db.prepare('SELECT id, seq, data FROM records WHERE vault = ? AND seq > ? ORDER BY seq LIMIT ?').bind(vault, since, PAGE + 1).all();
  return json({ records: results.slice(0, PAGE), more: results.length > PAGE });
}

export default {
  async fetch(req, env) {
    const { pathname } = new URL(req.url), route = `${req.method} ${pathname}`;
    if (route === 'GET /') return json({ service: 'leafmark-sync', version: 1 });

    const token = /^Bearer ([0-9a-f]{64})$/.exec(req.headers.get('authorization') ?? '')?.[1];
    if (!token) return fail(401, 'Missing or malformed token.');
    const vault = hex(await sha(token));

    try {
      if (route === 'POST /v1/vault') {
        // Only people who know the deployment's password may create vaults on it.
        if (!env.SIGNUP_PASSWORD) return fail(503, 'SIGNUP_PASSWORD is not set on this server.');
        const b = await body(req);
        if (typeof b?.password !== 'string' || !await same(b.password, env.SIGNUP_PASSWORD)) return fail(403, 'Wrong server password.');
        await env.DB.prepare('INSERT OR IGNORE INTO vaults (id, created) VALUES (?, ?)').bind(vault, Date.now()).run();
        return json({ ok: true });
      }
      if (!await env.DB.prepare('SELECT 1 FROM vaults WHERE id = ?').bind(vault).first()) return fail(403, 'This server does not know that sync code.');
      if (route === 'POST /v1/sync') return await sync(env.DB, vault, await body(req));
      if (route === 'DELETE /v1/vault') {
        await env.DB.batch([env.DB.prepare('DELETE FROM records WHERE vault = ?').bind(vault), env.DB.prepare('DELETE FROM vaults WHERE id = ?').bind(vault)]);
        return json({ ok: true });
      }
      return fail(404, 'Not found.');
    } catch (e) {
      console.error(e);
      return fail(500, 'The sync server had a problem.');
    }
  },
};

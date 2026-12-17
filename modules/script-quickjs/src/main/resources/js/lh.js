// Native Lighthouse script API: lh.* (variables, request, response, test/expect, sendRequest, cookies, ...)
// plus the sandboxed require() registry. Compat shims (pm, bru) build on this API.
const I = globalThis.__lhi, H = I.H, ctx = I.ctx, g = globalThis;
const { chai } = I;

// ------------------------------------------------------------------ headers
class HeaderList {
  constructor(list) { this._l = (list || []).map(h => ({ key: String(h.key), value: String(h.value), disabled: !!h.disabled })); }
  _find(k) { k = String(k).toLowerCase(); return this._l.findIndex(h => !h.disabled && h.key.toLowerCase() === k); }
  get(k) { const i = this._find(k); return i < 0 ? undefined : this._l[i].value; }
  getAll(k) { k = String(k).toLowerCase(); return this._l.filter(h => !h.disabled && h.key.toLowerCase() === k).map(h => h.value); }
  has(k) { return this._find(k) >= 0; }
  add(h, v) { if (typeof h === 'string' && v === undefined) { const i = h.indexOf(':'); h = { key: h.slice(0, i).trim(), value: h.slice(i + 1).trim() }; } else if (typeof h === 'string') h = { key: h, value: v }; this._l.push({ key: String(h.key), value: String(h.value), disabled: false }); }
  set(k, v) { if (typeof k === 'object') { v = k.value; k = k.key; } const i = this._find(k); if (i < 0) this._l.push({ key: String(k), value: String(v), disabled: false }); else this._l[i].value = String(v); }
  upsert(k, v) { this.set(k, v); }
  remove(k) { k = String(k).toLowerCase(); this._l = this._l.filter(h => h.key.toLowerCase() !== k); }
  delete(k) { this.remove(k); }
  clear() { this._l = []; }
  all() { return this._l.map(h => ({ key: h.key, value: h.value, disabled: h.disabled })); }
  each(fn) { this._l.forEach(h => fn(h)); }
  map(fn) { return this._l.map(h => fn(h)); }
  filter(fn) { return this._l.filter(h => fn(h)); }
  count() { return this._l.length; }
  toObject() { const o = {}; for (const h of this._l) if (!h.disabled) o[h.key] = h.value; return o; }
  toJSON() { return this.all(); }
}

// ------------------------------------------------------------------ variables
// ONE store behind every variable API (FR-JS-14): the global `variables` object, `lh.variables`, `lh.environment`, ... and the
// pm.* / bru.* shims. Seven layers, lowest precedence first (same order as lh.vars.Scope): global < collection < environment <
// folder < request < runtime < iteration data. Reads are EAGER-model reads (FR-ENV-13): a value is expanded once against the final
// precedence-resolved context, memoized, and the memo is dropped by every write (dependents re-evaluate on their next read).
const DYN = {
  $guid: () => I.uuid4(), $randomUUID: () => I.uuid4(), $timestamp: () => String(Math.floor(Date.now() / 1000)), $isoTimestamp: () => new Date().toISOString(),
  $randomInt: () => String(Math.floor(Math.random() * 1001)), $randomBoolean: () => String(Math.random() < 0.5), $randomAlphaNumeric: () => 'abcdefghijklmnopqrstuvwxyz0123456789'[Math.floor(Math.random() * 36)],
  $randomEmail: () => 'user' + Math.floor(Math.random() * 1e6) + '@example.com', $randomFirstName: () => ['Alex', 'Sam', 'Jo', 'Chris', 'Pat'][Math.floor(Math.random() * 5)], $randomLastName: () => ['Smith', 'Lee', 'Garcia', 'Khan', 'Rossi'][Math.floor(Math.random() * 5)],
  $randomColor: () => ['red', 'green', 'blue', 'cyan', 'magenta'][Math.floor(Math.random() * 5)],
};
const LAYERS = ['global', 'collection', 'environment', 'folder', 'request', 'runtime', 'iteration'];
const LAYER_ALIAS = { global: 'global', globals: 'global', collection: 'collection', environment: 'environment', env: 'environment', folder: 'folder', request: 'request', runtime: 'runtime', local: 'runtime', iteration: 'iteration', iterationData: 'iteration', data: 'iteration' };
const vctx = ctx.vars || {};
const isObj = v => v !== null && typeof v === 'object' && !Array.isArray(v);
const cloneV = v => (v !== null && typeof v === 'object') ? JSON.parse(JSON.stringify(v)) : v;
const store = Object.create(null), secretOf = Object.create(null), initial = Object.create(null), initialSecret = Object.create(null);
for (const L of LAYERS) {
  const m = new Map(); for (const [k, v] of Object.entries(vctx[L] || {})) m.set(k, v);
  store[L] = m; secretOf[L] = new Set((vctx.secrets || {})[L] || []);
  initial[L] = new Map([...m].map(([k, v]) => [k, cloneV(v)])); initialSecret[L] = new Set(secretOf[L]);
}
const externals = new Set(vctx.externals || []);
const dynPinned = Object.assign(Object.create(null), vctx.dynamic || {});
function dynValue(name) { if (name in dynPinned) return dynPinned[name]; if (DYN[name]) return (dynPinned[name] = DYN[name]()); return undefined; }

function nameOf(accessor) { if (typeof accessor === 'number') accessor = String(accessor); if (typeof accessor !== 'string' || accessor.length === 0) throw new TypeError('variables: the accessor must be a non-empty string'); return accessor; }
function layerOf(opts, dflt) {
  if (opts === undefined || opts === null) return dflt;
  const sc = typeof opts === 'string' ? opts : opts.scope;
  if (sc === undefined || sc === null) return dflt;
  const L = LAYER_ALIAS[sc]; if (!L) throw new Error(`variables: unknown scope '${sc}' (use ${Object.keys(LAYER_ALIAS).join(', ')})`);
  return L;
}
function find(name, only) {
  if (only) { const m = store[only]; return m.has(name) ? { layer: only, v: m.get(name) } : undefined; }
  for (let i = LAYERS.length - 1; i >= 0; i--) { const m = store[LAYERS[i]]; if (m.has(name)) return { layer: LAYERS[i], v: m.get(name) }; }
  return undefined;
}
// An exact name wins; otherwise a defined name that is a dotted prefix and holds an object is navigated (set('a', {b: 1}) -> a.b).
function findDeep(name, only) {
  const e = find(name, only); if (e) return e;
  if (name.indexOf('.') < 0) return undefined;
  const parts = name.split('.');
  for (let i = parts.length - 1; i >= 1; i--) {
    const ownerName = parts.slice(0, i).join('.'), owner = find(ownerName, only);
    if (!owner || owner.v === null || typeof owner.v !== 'object') continue;
    let cur = owner.v, ok = true;
    for (let j = i; j < parts.length; j++) { if (cur !== null && typeof cur === 'object' && Object.prototype.hasOwnProperty.call(cur, parts[j])) cur = cur[parts[j]]; else { ok = false; break; } }
    if (ok) return { layer: owner.layer, v: cur, owner: ownerName };
  }
  return undefined;
}
function allNames(only) { const out = new Set(); for (const L of (only ? [only] : LAYERS)) for (const k of store[L].keys()) out.add(k); return out; }

// ---- eager expansion (port of lh.vars.ResolvedVariables)
const memo = new Map(); const stack = []; const accs = [];
const newAcc = () => ({ unresolved: new Set(), cyclic: new Set(), cycles: [], deferred: new Set() });
function mergeAcc(a, r) { r.unresolved.forEach(x => a.unresolved.add(x)); r.cyclic.forEach(x => a.cyclic.add(x)); r.cycles.forEach(x => a.cycles.push(x)); r.deferred.forEach(x => a.deferred.add(x)); }
const str = v => (v === null || v === undefined) ? '' : typeof v === 'object' ? JSON.stringify(v) : String(v);
function matchingClose(t, open) {
  let depth = 0, i = open;
  while (i < t.length - 1) {
    const c = t[i], d = t[i + 1];
    if (c === '{' && d === '{') { depth++; i += 2; continue; }
    if (c === '}' && d === '}') { depth--; if (depth === 0) return i; i += 2; continue; }
    i++;
  }
  return -1;
}
function render(text, acc) {
  if (text.indexOf('{{') < 0) return text;
  let out = '', i = 0;
  while (i < text.length) {
    const open = text.indexOf('{{', i);
    if (open < 0) { out += text.slice(i); break; }
    out += text.slice(i, open);
    const close = matchingClose(text, open);
    if (close < 0) { out += text.slice(open); break; }
    const inner = render(text.slice(open + 2, close), acc);
    const r = reference(inner.trim(), acc);
    out += r === null ? '{{' + inner + '}}' : r;
    i = close + 2;
  }
  return out;
}
function reference(name, acc) {
  if (!name) return null;
  if (findDeep(name)) {
    const at = stack.indexOf(name);
    if (at >= 0 || stack.length >= 16) {
      acc.cyclic.add(name);
      const path = (at >= 0 ? stack.slice(at) : stack.slice()).concat(name);
      if (at >= 0) for (let k = at; k < accs.length; k++) { accs[k].cyclic.add(name); accs[k].cycles.push(path); }
      else if (accs.length) { accs[accs.length - 1].cyclic.add(name); accs[accs.length - 1].cycles.push(path); }
      return null;
    }
    const rec = winnerRecord(name); mergeAcc(acc, rec.acc);
    return str(rec.value);
  }
  if (name[0] === '$') { const d = dynValue(name); if (d !== undefined) return d; }
  if (externals.has(name)) { acc.deferred.add(name); return '{{' + name + '}}'; }
  acc.unresolved.add(name); return null;
}
function compute(name, e) {
  const acc = newAcc(); let value = e.v;
  if (typeof value === 'string' && value.indexOf('{{') >= 0) {
    stack.push(name); accs.push(acc);
    try { value = render(value, acc); } finally { stack.pop(); accs.pop(); }
  }
  return { name, value, raw: e.v, layer: e.layer, owner: e.owner, acc };
}
function winnerRecord(name) {
  let r = memo.get(name); if (r) return r;
  const e = findDeep(name); if (!e) return undefined;
  r = compute(name, e); memo.set(name, r); return r;
}
function checkCycle(rec) {
  if (rec.acc.cyclic.size) throw new Error(`variables: cyclic reference while expanding '${rec.name}': ${rec.acc.cycles.length ? rec.acc.cycles[0].join(' -> ') : [...rec.acc.cyclic].join(', ')}`);
}
function expand(text) { return typeof text === 'string' ? render(text, newAcc()) : text; }

// ---- reads
function leaf(name, only, raw, strict) {
  const e = findDeep(name, only);
  if (!e) return undefined;
  if (raw) return cloneV(e.v);
  const w = only ? findDeep(name) : e;
  const rec = (w && w.layer === e.layer) ? winnerRecord(name) : compute(name, e);
  if (strict) checkCycle(rec);
  return cloneV(rec.value);
}
function subtree(prefix, only, raw) {
  const p = prefix + '.'; let out;
  for (const n of allNames(only)) {
    if (!n.startsWith(p)) continue;
    const v = leaf(n, only, raw, false);
    out = out || {};
    const parts = n.slice(p.length).split('.'); let cur = out;
    for (let i = 0; i < parts.length - 1; i++) { if (!isObj(cur[parts[i]])) cur[parts[i]] = {}; cur = cur[parts[i]]; }
    cur[parts[parts.length - 1]] = v;
  }
  return out;
}
function getValue(accessor, opts, raw, strict) {
  const name = nameOf(accessor), only = layerOf(opts);
  const v = leaf(name, only, raw, strict);
  return v !== undefined || findDeep(name, only) ? v : subtree(name, only, raw);
}
function hasValue(accessor, opts) {
  const name = nameOf(accessor), only = layerOf(opts);
  if (findDeep(name, only)) return true;
  const p = name + '.'; for (const n of allNames(only)) if (n.startsWith(p)) return true;
  return false;
}
function flatInto(out, p, v) { if (isObj(v)) { for (const k of Object.keys(v)) flatInto(out, p + '.' + k, v[k]); } else out.set(p, v); }
function allValues(opts) {
  const only = layerOf(opts), out = {};
  for (const n of allNames(only)) { const f = new Map(); flatInto(f, n, leaf(n, only, false, false)); for (const [k, v] of f) out[k] = v === undefined || v === null ? '' : Array.isArray(v) ? JSON.stringify(v) : String(v); }
  return out;
}
function whereIs(accessor) {
  const name = nameOf(accessor), e = findDeep(name);
  if (!e) return undefined;
  const owner = e.owner || name, no = (vctx.nameOrigins || {})[e.layer];
  return { scope: e.layer, origin: (no && no[owner]) || (vctx.origins || {})[e.layer] || null, secret: secretOf[e.layer].has(owner), shadows: LAYERS.filter(x => x !== e.layer && store[x].has(owner)) };
}
function diagnostics() {
  const out = [];
  for (const n of [...allNames()].sort()) {
    const rec = winnerRecord(n); if (!rec) continue;
    for (const r of rec.acc.unresolved) out.push({ name: n, scope: rec.layer, kind: 'unresolved', ref: r });
    for (const r of rec.acc.cyclic) out.push({ name: n, scope: rec.layer, kind: 'cyclic', ref: r });
    for (const r of rec.acc.deferred) out.push({ name: n, scope: rec.layer, kind: 'deferred', ref: r });
  }
  return out;
}

// ---- writes
function putTyped(L, name, v, secret) { if (typeof name !== 'string' || !name.length) throw new Error('variable name is required'); store[L].set(name, v); if (secret) secretOf[L].add(name); memo.clear(); }
function dropName(L, name, withSubtree) {
  let hit = store[L].delete(name); secretOf[L].delete(name);
  if (withSubtree) { const p = name + '.'; for (const k of [...store[L].keys()]) if (k.startsWith(p)) { store[L].delete(k); secretOf[L].delete(k); hit = true; } }
  if (hit) memo.clear(); return hit;
}
function clearLayer(L) { store[L].clear(); secretOf[L].clear(); memo.clear(); }
// The strict API: strings only (numbers/booleans stringified), objects flattened to dotted leaves.
function setValue(accessor, value, opts) {
  const L = layerOf(opts, 'runtime'), name = nameOf(accessor), secret = !!(opts && typeof opts === 'object' && opts.secret);
  if (value === undefined) throw new TypeError(`variables.set('${name}'): a value is required (use unset() to remove a variable)`);
  if (value !== null && typeof value === 'object') {
    dropName(L, name, true);
    const walk = (pth, v) => { if (isObj(v)) { for (const k of Object.keys(v)) walk(pth + '.' + k, v[k]); } else putTyped(L, pth, v === null || v === undefined ? '' : Array.isArray(v) ? JSON.stringify(v) : String(v), secret); };
    walk(name, value);
    return;
  }
  putTyped(L, name, value === null ? '' : String(value), secret);
}
function unsetValue(accessor, opts) { dropName(layerOf(opts, 'runtime'), nameOf(accessor), true); }

// ---- asynchronous half: `kp:` secrets, .env, process.env are only resolved on request (they may unlock a vault)
const extMemo = new Map();
// the PROMISE is memoized, so concurrent async reads of the same reference cause one host lookup
function extValue(name) { if (!extMemo.has(name)) extMemo.set(name, (async () => { try { return await H.external(name); } catch (e) { return null; } })()); return extMemo.get(name); }
async function resolveText(s) {
  if (typeof s !== 'string' || s.indexOf('{{') < 0) return s;
  const re = /\{\{\s*([^{}]+?)\s*\}\}/g, names = new Set(); let m;
  while ((m = re.exec(s))) if (m[1][0] !== '$') names.add(m[1]);
  const vals = new Map(); for (const n of names) { const v = await extValue(n); if (typeof v === 'string') vals.set(n, v); }
  return s.replace(/\{\{\s*([^{}]+?)\s*\}\}/g, (mm, n) => vals.has(n) ? vals.get(n) : mm);
}
async function resolveDeep(v) { if (typeof v === 'string') return resolveText(v); if (Array.isArray(v)) { const o = []; for (const x of v) o.push(await resolveDeep(x)); return o; } if (isObj(v)) { const o = {}; for (const k of Object.keys(v)) o[k] = await resolveDeep(v[k]); return o; } return v; }

// ---- the public API
const variables = {
  get: (accessor, opts) => getValue(accessor, opts, false, true),
  getRaw: (accessor, opts) => getValue(accessor, opts, true, false),
  has: hasValue, all: allValues, where: whereIs, expand, diagnostics,
  set: setValue, unset: unsetValue,
  resolve: async (accessor, opts) => resolveDeep(getValue(accessor, opts, false, true)),
  expandAsync: async text => resolveText(expand(String(text))),
};
const interpolate = expand;

// Legacy scope views (lh.environment, pm.collectionVariables, ...): typed values, expanded on read, no object flattening.
class ScopeView {
  constructor(name, write, reads) { this.name = name; this._w = write; this._r = reads || [write]; }
  get(k) { const key = String(k), L = this._r.find(x => store[x].has(key)); return L ? leaf(key, L, false, false) : getValue(key, this._r.length === 1 ? { scope: this._w } : undefined, false, false); }
  set(k, v) { if (k === undefined || k === null) throw new Error('variable name is required'); putTyped(this._w, String(k), v); return this; }
  has(k) { return this._r.some(L => store[L].has(String(k))); }
  unset(k) { dropName(this._w, String(k), false); }
  clear() { clearLayer(this._w); }
  toObject() { const o = {}; for (const L of [...this._r].reverse()) for (const k of store[L].keys()) o[k] = leaf(k, L, false, false); return o; }
  replaceIn(s) { return expand(s); }
}
const scopes = {
  global: new ScopeView('global', 'global'), collection: new ScopeView('collection', 'collection'), environment: new ScopeView('environment', 'environment'),
  local: new ScopeView('local', 'runtime', ['runtime', 'request', 'folder']), iterationData: new ScopeView('iterationData', 'iteration'),
};
// `lh.variables`: the same read API plus the legacy typed `set`/`toObject`/`clear`/`replaceIn`.
const legacyVariables = Object.assign({}, variables, {
  set: (k, v) => { putTyped('runtime', nameOf(k), v); },
  unset: k => { dropName('runtime', nameOf(k), false); },
  clear: () => clearLayer('runtime'),
  toObject() { const o = {}; for (const n of allNames()) o[n] = leaf(n, undefined, false, false); return o; },
  replaceIn: expand,
});

// ------------------------------------------------------------------ request / response
class Body {
  constructor(b) { b = b || {}; this.mode = b.mode || 'none'; this.raw = b.raw; this.urlencoded = b.urlencoded || []; this.formdata = b.formdata || []; this.file = b.file; this.contentType = b.contentType; }
  toString() { return this.mode === 'raw' ? (this.raw || '') : ''; }
  toJSON() { return { mode: this.mode, raw: this.raw, urlencoded: this.urlencoded, formdata: this.formdata, file: this.file, contentType: this.contentType }; }
}
const rq = ctx.request;
const request = rq ? { name: rq.name || (ctx.info && ctx.info.requestName) || '', method: rq.method || 'GET', url: rq.url || '', headers: new HeaderList(rq.headers), body: new Body(rq.body), timeoutMs: rq.timeoutMs, maxRedirects: rq.maxRedirects, auth: rq.auth, sent: rq.sent ? { method: rq.sent.method, url: rq.sent.url, httpVersion: rq.sent.httpVersion, headers: new HeaderList(rq.sent.headers), body: rq.sent.body ?? undefined } : undefined } : undefined;
// `sql` requests: the script text is the request body; `lh.request.sql` reads and (in pre-request scripts) rewrites it.
if (request) Object.defineProperty(request, 'sql', { get() { return request.body.raw ?? ''; }, set(v) { request.body.mode = 'raw'; request.body.raw = String(v); }, enumerable: false });
// One frame of a streamed exchange (WebSocket, SSE, MQTT, Socket.IO, ...): response.frames[i].
class LhFrame {
  constructor(f) { this.index = f.index; this.direction = f.direction; this.time = f.timeMs; this.type = f.type; this.size = f.size; this.event = f.event ?? undefined; this.id = f.id ?? undefined; this.meta = f.meta || {}; this.binary = f.data === undefined || f.data === null; this._text = f.data ?? undefined; this._b64 = f.dataBase64 ?? undefined; }
  get data() { return this._text; }
  text() { return this._text !== undefined ? this._text : (this._b64 !== undefined ? I.utf8dec(I.b64dec(this._b64)) : ''); }
  json() { return JSON.parse(this.text()); }
  bytes() { return this._b64 !== undefined ? I.b64dec(this._b64) : I.utf8enc(this._text ?? ''); }
}
// `sql` requests: the response body is JSON (rows as objects); the engine marks it with the `lh-sql` header.
class LhResponse {
  constructor(r) { this.code = r.code; this.status = r.status || ''; this.headers = new HeaderList(r.headers); this.responseTime = r.responseTime || 0; this.size = r.size ?? 0; this._text = r.body; this._b64 = r.bodyBase64; this._json = undefined; this._parsed = false; this.cookies = r.cookies || []; this.frames = (r.frames || []).map(f => new LhFrame(f)); }
  text() { if (this._text === undefined && this._b64 !== undefined) this._text = I.utf8dec(I.b64dec(this._b64)); return this._text ?? ''; }
  json(reviver) { if (!this._parsed) { const t = this.text(); this._json = JSON.parse(String(t).replace(/^﻿/, ''), reviver); this._parsed = true; } return this._json; }
  get contentType() { return this.headers.get('content-type'); }
  get ok() { return this.code >= 200 && this.code < 300; }
  get _sql() { if (this.__sql === undefined) { this.__sql = this.headers.get('lh-sql') ? this.json() : null; } return this.__sql; }
  // SQL requests (docs/sql.md): rows/columns of the first result set, every result set, the update count and the error of a failed statement.
  get rows() { const d = this._sql; return d ? d.rows : undefined; }
  get columns() { const d = this._sql; return d ? d.columns : undefined; }
  get resultSets() { const d = this._sql; return d ? d.resultSets : undefined; }
  get updateCount() { const d = this._sql; return d ? d.updateCount : undefined; }
  get error() { const d = this._sql; return d ? (d.error || undefined) : undefined; }
  get time() { return this.responseTime; }
  stream() { return I.b64dec(this._b64 !== undefined ? this._b64 : I.b64enc(I.utf8enc(this.text()))); }
}
const response = ctx.response ? new LhResponse(ctx.response) : undefined;

// ------------------------------------------------------------------ tests
const results = []; const inflight = [];
const fmtErr = e => (e && e.name && e.name !== 'Error' ? e.name + ': ' : '') + (e && e.message !== undefined ? e.message : String(e));
function record(rec) { const p = H.report({ name: rec.name, passed: rec.passed, skipped: rec.skipped, error: rec.error }).catch(() => {}); inflight.push(p); }
function test(name, fn) {
  const rec = { name: String(name), passed: true, skipped: false, error: null }; results.push(rec);
  if (typeof fn !== 'function') { record(rec); return; }
  try {
    const r = fn();
    if (r && typeof r.then === 'function') { const p = r.then(() => {}, e => { rec.passed = false; rec.error = fmtErr(e); }).then(() => record(rec)); inflight.push(p); return p; }
  } catch (e) { rec.passed = false; rec.error = fmtErr(e); }
  record(rec);
}
test.skip = (name) => { const rec = { name: String(name), passed: true, skipped: true, error: null }; results.push(rec); record(rec); };

// ------------------------------------------------------------------ sendRequest
const toDesc = (r, o = {}) => {
  if (typeof r === 'string') r = { url: r };
  const hs = r.headers instanceof HeaderList ? r.headers.all() : Array.isArray(r.headers) ? r.headers : Object.entries(r.headers || {}).map(([key, value]) => ({ key, value }));
  let body = r.body, b64 = null;
  if (body instanceof Body) body = body.toJSON();
  if (typeof body === 'string') b64 = I.b64enc(I.utf8enc(body));
  else if (body && body.mode === 'raw') b64 = I.b64enc(I.utf8enc(body.raw || ''));
  else if (body && body.mode === 'urlencoded') { b64 = I.b64enc(I.utf8enc((body.urlencoded || []).filter(p => !p.disabled).map(p => encodeURIComponent(p.key) + '=' + encodeURIComponent(p.value)).join('&'))); if (!hs.some(h => h.key.toLowerCase() === 'content-type')) hs.push({ key: 'Content-Type', value: 'application/x-www-form-urlencoded' }); }
  else if (body && typeof body === 'object' && !body.mode) b64 = I.b64enc(I.utf8enc(JSON.stringify(body)));
  return { url: interpolate(String(r.url)), method: String(r.method || 'GET').toUpperCase(), headers: hs.filter(h => !h.disabled).map(h => [h.key, interpolate(String(h.value))]), bodyBase64: b64, timeoutMs: r.timeoutMs ?? o.timeoutMs };
};
async function sendRequest(r, cb) {
  const d = toDesc(r);
  try {
    const x = await I.http(d);
    const res = new LhResponse({ code: x.status, status: x.statusText, headers: x.headers.map(([key, value]) => ({ key, value })), bodyBase64: x.bodyBase64, responseTime: x.responseTime, size: x.bodyBase64 ? I.b64dec(x.bodyBase64).length : 0 });
    if (cb) { cb(null, res); return; }
    return res;
  } catch (e) { if (cb) { cb(e, undefined); return; } throw e; }
}

// ------------------------------------------------------------------ control flow, cookies, info
const flow = { nextSet: false, next: null, skip: false };
const cookieMut = []; const cookieVals = Object.assign(Object.create(null), ctx.cookies || {});
const cookies = {
  get: n => cookieVals[n], has: n => n in cookieVals, toObject: () => Object.assign({}, cookieVals),
  set(n, v, o) { cookieVals[n] = String(v); cookieMut.push({ op: 'set', name: String(n), value: String(v), options: o || {} }); },
  delete(n) { delete cookieVals[n]; cookieMut.push({ op: 'delete', name: String(n) }); }, clear() { for (const k of Object.keys(cookieVals)) delete cookieVals[k]; cookieMut.push({ op: 'clear' }); },
};
const execution = {
  setNextRequest(n) { flow.nextSet = true; flow.next = n === undefined ? null : n; },
  skipRequest() { if (ctx.phase !== 'pre') throw new Error('skipRequest() is only available in pre-request scripts'); flow.skip = true; },
  location: ctx.info && ctx.info.location || [],
};
const info = Object.assign({ eventName: ctx.phase === 'pre' ? 'prerequest' : 'test', iteration: 0, iterationCount: 1, requestName: request ? request.name : '', requestId: '' }, ctx.info || {});

let aiToolHook = null;
const lh = {
  variables: legacyVariables, vars: variables, environment: scopes.environment, collectionVariables: scopes.collection, globals: scopes.global, iterationData: scopes.iterationData,
  request, response, test, expect: chai.expect, assert: chai.assert, sendRequest, cookies, info, execution, interpolate,
  setNextRequest: execution.setNextRequest, skipRequest: execution.skipRequest,
  // Normalized view of an `ai` request (text, toolCalls, stopReason, usage, ...): the engine delivers it in the `lh-ai` response header.
  // In pre-request scripts it is an object that offers `lh.ai.onToolCall(fn)`: conversation mode asks it for tool results (see docs/ai-mcp.md).
  get ai() {
    const h = response && response.headers.get('lh-ai');
    const view = h ? JSON.parse(h) : (ctx.phase === 'pre' || ctx.aiToolCall ? {} : undefined);
    if (view && ctx.phase === 'pre') Object.defineProperty(view, 'onToolCall', { value: fn => { if (typeof fn !== 'function') throw new TypeError('lh.ai.onToolCall expects a function'); aiToolHook = fn; }, enumerable: false });
    return view;
  },
  sleep: ms => new Promise(r => setTimeout(r, ms)),
  runRequest: async path => { if (!H.runRequest) throw new Error('runRequest is not available in this context'); const x = await H.runRequest(String(path)); return new LhResponse({ code: x.status, status: x.statusText, headers: x.headers.map(([key, value]) => ({ key, value })), bodyBase64: x.bodyBase64, responseTime: x.responseTime }); },
  env: { processEnv: Object.assign({}, ctx.processEnv || {}), collectionPath: ctx.collectionPath || '', environmentName: ctx.environmentName || '' },
};
I.variables = variables; I.lh = lh; I.HeaderList = HeaderList; I.LhResponse = LhResponse; I.Body = Body; I.interpolate = interpolate; I.scopes = scopes; I.flow = flow; I.toDesc = toDesc;
Object.defineProperty(g, 'lh', { value: lh, writable: false, configurable: true, enumerable: false });
Object.defineProperty(g, 'variables', { value: variables, writable: true, configurable: true, enumerable: false });
Object.defineProperty(g, 'chai', { value: chai, configurable: true, writable: true, enumerable: false });

// ------------------------------------------------------------------ require() sandbox
// Modules are embedded ahead of time (static scan of require('literal') by the host); there is no
// filesystem or dynamic loading at runtime. Keys: builtin names ('lodash') or collection paths ('/lib/x.js').
const registry = I.modules; const cache = new Map();
const normalize = p => { const out = []; for (const s of p.split('/')) { if (s === '' || s === '.') continue; if (s === '..') { if (!out.length) throw new Error('Cannot require a path outside the collection'); out.pop(); } else out.push(s); } return '/' + out.join('/'); };
const GLOBAL = 'global:';
const dirOf = p => { const i = p.lastIndexOf('/'); if (p.startsWith(GLOBAL)) return i <= GLOBAL.length ? GLOBAL + '/' : p.slice(0, i); return p.slice(0, i) || '/'; };
const isBundled = k => !k.startsWith('/') && !k.startsWith('@') && !k.startsWith(GLOBAL);
function makeRequire(fromDir) {
  return function require(spec) {
    spec = String(spec); if (spec.startsWith('node:')) spec = spec.slice(5);
    let key;
    if (spec.startsWith('./') || spec.startsWith('../') || spec.startsWith('/')) {
      const ns = fromDir.startsWith(GLOBAL) ? GLOBAL : '';
      const dir = ns ? fromDir.slice(GLOBAL.length) : fromDir;
      const base = spec.startsWith('/') ? normalize(spec) : normalize(dir + '/' + spec);
      key = [base, base + '.js', base + '.json', base + '/index.js'].map(k => ns + k).find(k => k in registry);
      if (!key) throw new Error(`Cannot find module '${spec}' (relative modules must be required with a string literal inside the ${ns ? 'global scripts' : 'collection'} folder)`);
    } else {
      key = (spec in registry && isBundled(spec)) ? spec : null;
      if (!key) {
        const miss = registry['@miss:' + fromDir + '|' + spec]; if (typeof miss === 'string') throw new Error(miss);
        const lib = registry['@lib:' + fromDir + '|' + spec]; if (typeof lib === 'string') key = lib;
      }
      if (!key) throw new Error(`Cannot find module '${spec}'. Available bundled modules: ${Object.keys(registry).filter(isBundled).sort().join(', ') || '(none loaded)'}; dynamic require() is not supported, use a string literal.`);
    }
    const fn = registry[key];
    if (cache.has(fn)) return cache.get(fn).exports;
    const mod = { exports: {}, id: key, filename: key }; cache.set(fn, mod);
    fn.call(mod.exports, mod, mod.exports, makeRequire(dirOf(key)), key, dirOf(key));
    return mod.exports;
  };
}
I.makeRequire = makeRequire;
const rootRequire = makeRequire(ctx.scriptDir || '/');
Object.defineProperty(g, 'require', { value: rootRequire, writable: true, configurable: true, enumerable: false });
Object.defineProperty(g, 'module', { value: { exports: {} }, writable: true, configurable: true, enumerable: false });
Object.defineProperty(g, 'exports', { value: g.module.exports, writable: true, configurable: true, enumerable: false });

// ------------------------------------------------------------------ net change log (what the host persists)
// Net effect per layer against the snapshot the script started with. Objects are flattened to dotted leaves; unchanged values are not reported.
function flatLayer(map) { const out = new Map(); for (const [k, v] of map) flatInto(out, k, v); return out; }
function secretFlag(set, n) { if (set.has(n)) return true; let p = n, i; while ((i = p.lastIndexOf('.')) > 0) { p = p.slice(0, i); if (set.has(p)) return true; } return false; }
function varChanges() {
  const out = [];
  for (const L of LAYERS) {
    const b = flatLayer(initial[L]), a = flatLayer(store[L]);
    for (const [k, v] of a) {
      const sec = secretFlag(secretOf[L], k);
      if (!b.has(k) || JSON.stringify(b.get(k)) !== JSON.stringify(v) || (sec && !secretFlag(initialSecret[L], k))) out.push({ scope: L, key: k, value: v, deleted: false, secret: sec });
    }
    for (const k of b.keys()) if (!a.has(k)) out.push({ scope: L, key: k, deleted: true, secret: false });
  }
  return out;
}

// ------------------------------------------------------------------ run wrapper
I.finish = async function (mainFn) {
  let error = null;
  try { await mainFn(); await I.drainTimers(); } catch (e) { error = { name: (e && e.name) || 'Error', message: e && e.message !== undefined ? String(e.message) : String(e), stack: e && e.stack ? String(e.stack) : null }; }
  try { let n = -1; while (n !== inflight.length) { n = inflight.length; await Promise.all(inflight.slice()); await I.drainTimers(); } } catch (e) { error = error || { name: 'Error', message: String(e), stack: null }; }
  let aiTool = null;
  if (ctx.aiToolCall && aiToolHook && !error) {
    try {
      const c = ctx.aiToolCall, r = await aiToolHook({ id: c.id, name: c.name, arguments: c.arguments === undefined ? null : c.arguments, argumentsRaw: c.argumentsRaw });
      if (r !== undefined && r !== null) aiTool = { text: typeof r === 'string' ? r : JSON.stringify(r), failed: false };
    } catch (e) { aiTool = { text: e && e.message !== undefined ? String(e.message) : String(e), failed: true }; }
  }
  I.stopTimers();
  const layerObj = L => { const o = {}; for (const [k, v] of store[L]) o[k] = v; return o; };
  const vars = { global: layerObj('global'), collection: layerObj('collection'), environment: layerObj('environment'), local: layerObj('runtime'), iterationData: layerObj('iteration') };
  const layers = { secrets: {}, origins: vctx.origins || {}, nameOrigins: vctx.nameOrigins || {}, dynamic: Object.assign({}, dynPinned), externals: [...externals] };
  for (const L of LAYERS) { layers[L] = layerObj(L); layers.secrets[L] = [...secretOf[L]]; }
  const out = {
    error, tests: results.map(r => ({ name: r.name, passed: r.passed, skipped: r.skipped, error: r.error })), variables: vars, layers, varChanges: varChanges(),
    nextRequest: flow.nextSet ? { value: flow.next } : null, skipRequest: flow.skip, cookieChanges: cookieMut, errors: I.errors.slice(), aiToolResult: aiTool,
  };
  if (request) out.request = { name: request.name, method: request.method, url: request.url, headers: request.headers.all(), body: request.body.toJSON(), timeoutMs: request.timeoutMs, maxRedirects: request.maxRedirects, sent: request.sent ? { method: request.sent.method, url: request.sent.url, httpVersion: request.sent.httpVersion, headers: request.sent.headers.all() } : undefined };
  return out;
};

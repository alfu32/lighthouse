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
const DYN = {
  $guid: () => I.uuid4(), $randomUUID: () => I.uuid4(), $timestamp: () => String(Math.floor(Date.now() / 1000)), $isoTimestamp: () => new Date().toISOString(),
  $randomInt: () => String(Math.floor(Math.random() * 1001)), $randomBoolean: () => String(Math.random() < 0.5), $randomAlphaNumeric: () => 'abcdefghijklmnopqrstuvwxyz0123456789'[Math.floor(Math.random() * 36)],
  $randomEmail: () => 'user' + Math.floor(Math.random() * 1e6) + '@example.com', $randomFirstName: () => ['Alex', 'Sam', 'Jo', 'Chris', 'Pat'][Math.floor(Math.random() * 5)], $randomLastName: () => ['Smith', 'Lee', 'Garcia', 'Khan', 'Rossi'][Math.floor(Math.random() * 5)],
  $randomColor: () => ['red', 'green', 'blue', 'cyan', 'magenta'][Math.floor(Math.random() * 5)],
};
class Scope {
  constructor(name, init) { this.name = name; this._v = Object.assign(Object.create(null), init || {}); this._init = JSON.stringify(init || {}); }
  get(k) { return this._v[k]; }
  set(k, v) { if (k === undefined || k === null) throw new Error('variable name is required'); this._v[String(k)] = v; return this; }
  has(k) { return k in this._v; }
  unset(k) { delete this._v[k]; }
  clear() { for (const k of Object.keys(this._v)) delete this._v[k]; }
  toObject() { return Object.assign({}, this._v); }
  replaceIn(s) { return interpolate(s); }
}
const scopes = {};
for (const n of ['global', 'collection', 'environment', 'local', 'iterationData']) scopes[n] = new Scope(n, (ctx.variables || {})[n]);
const ORDER = ['local', 'iterationData', 'environment', 'collection', 'global'];
const resolve = k => { for (const n of ORDER) if (scopes[n].has(k)) return { found: true, value: scopes[n].get(k) }; return { found: false }; };
function interpolate(s) {
  if (typeof s !== 'string') return s;
  let prev = null, cur = s, depth = 0;
  while (cur !== prev && depth++ < 10) { prev = cur; cur = cur.replace(/\{\{\s*([^{}]+?)\s*\}\}/g, (m, k) => { if (k[0] === '$' && DYN[k]) return DYN[k](); const r = resolve(k); return r.found ? (typeof r.value === 'object' ? JSON.stringify(r.value) : String(r.value)) : m; }); }
  return cur;
}
const variables = {
  get: k => { const r = resolve(k); return r.found ? r.value : undefined; }, set: (k, v) => scopes.local.set(k, v), has: k => resolve(k).found,
  unset: k => scopes.local.unset(k), clear: () => scopes.local.clear(),
  toObject() { const o = {}; for (const n of [...ORDER].reverse()) Object.assign(o, scopes[n].toObject()); return o; }, replaceIn: interpolate,
};

// ------------------------------------------------------------------ request / response
class Body {
  constructor(b) { b = b || {}; this.mode = b.mode || 'none'; this.raw = b.raw; this.urlencoded = b.urlencoded || []; this.formdata = b.formdata || []; this.file = b.file; this.contentType = b.contentType; }
  toString() { return this.mode === 'raw' ? (this.raw || '') : ''; }
  toJSON() { return { mode: this.mode, raw: this.raw, urlencoded: this.urlencoded, formdata: this.formdata, file: this.file, contentType: this.contentType }; }
}
const rq = ctx.request;
const request = rq ? { name: rq.name || (ctx.info && ctx.info.requestName) || '', method: rq.method || 'GET', url: rq.url || '', headers: new HeaderList(rq.headers), body: new Body(rq.body), timeoutMs: rq.timeoutMs, maxRedirects: rq.maxRedirects, auth: rq.auth } : undefined;
class LhResponse {
  constructor(r) { this.code = r.code; this.status = r.status || ''; this.headers = new HeaderList(r.headers); this.responseTime = r.responseTime || 0; this.size = r.size ?? 0; this._text = r.body; this._b64 = r.bodyBase64; this._json = undefined; this._parsed = false; this.cookies = r.cookies || []; }
  text() { if (this._text === undefined && this._b64 !== undefined) this._text = I.utf8dec(I.b64dec(this._b64)); return this._text ?? ''; }
  json(reviver) { if (!this._parsed) { const t = this.text(); this._json = JSON.parse(String(t).replace(/^﻿/, ''), reviver); this._parsed = true; } return this._json; }
  get contentType() { return this.headers.get('content-type'); }
  get ok() { return this.code >= 200 && this.code < 300; }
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

const lh = {
  variables, environment: scopes.environment, collectionVariables: scopes.collection, globals: scopes.global, iterationData: scopes.iterationData,
  request, response, test, expect: chai.expect, assert: chai.assert, sendRequest, cookies, info, execution, interpolate,
  setNextRequest: execution.setNextRequest, skipRequest: execution.skipRequest,
  sleep: ms => new Promise(r => setTimeout(r, ms)),
  runRequest: async path => { if (!H.runRequest) throw new Error('runRequest is not available in this context'); const x = await H.runRequest(String(path)); return new LhResponse({ code: x.status, status: x.statusText, headers: x.headers.map(([key, value]) => ({ key, value })), bodyBase64: x.bodyBase64, responseTime: x.responseTime }); },
  env: { processEnv: Object.assign({}, ctx.processEnv || {}), collectionPath: ctx.collectionPath || '', environmentName: ctx.environmentName || '' },
};
I.lh = lh; I.HeaderList = HeaderList; I.LhResponse = LhResponse; I.Body = Body; I.interpolate = interpolate; I.scopes = scopes; I.flow = flow; I.toDesc = toDesc;
Object.defineProperty(g, 'lh', { value: lh, writable: false, configurable: true, enumerable: false });
Object.defineProperty(g, 'chai', { value: chai, configurable: true, writable: true, enumerable: false });

// ------------------------------------------------------------------ require() sandbox
// Modules are embedded ahead of time (static scan of require('literal') by the host); there is no
// filesystem or dynamic loading at runtime. Keys: builtin names ('lodash') or collection paths ('/lib/x.js').
const registry = I.modules; const cache = new Map();
const normalize = p => { const out = []; for (const s of p.split('/')) { if (s === '' || s === '.') continue; if (s === '..') { if (!out.length) throw new Error('Cannot require a path outside the collection'); out.pop(); } else out.push(s); } return '/' + out.join('/'); };
const dirOf = p => p.slice(0, p.lastIndexOf('/')) || '/';
function makeRequire(fromDir) {
  return function require(spec) {
    spec = String(spec); if (spec.startsWith('node:')) spec = spec.slice(5);
    let key;
    if (spec.startsWith('./') || spec.startsWith('../') || spec.startsWith('/')) {
      const base = spec.startsWith('/') ? normalize(spec) : normalize(fromDir + '/' + spec);
      key = [base, base + '.js', base + '.json', base + '/index.js'].find(k => k in registry);
      if (!key) throw new Error(`Cannot find module '${spec}' (relative modules must be required with a string literal inside the collection folder)`);
    } else {
      key = spec in registry ? spec : null;
      if (!key) throw new Error(`Cannot find module '${spec}'. Available bundled modules: ${Object.keys(registry).filter(k => !k.startsWith('/')).sort().join(', ') || '(none loaded)'}; dynamic require() is not supported, use a string literal.`);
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

// ------------------------------------------------------------------ run wrapper
I.finish = async function (mainFn) {
  let error = null;
  try { await mainFn(); await I.drainTimers(); } catch (e) { error = { name: (e && e.name) || 'Error', message: e && e.message !== undefined ? String(e.message) : String(e), stack: e && e.stack ? String(e.stack) : null }; }
  try { let n = -1; while (n !== inflight.length) { n = inflight.length; await Promise.all(inflight.slice()); await I.drainTimers(); } } catch (e) { error = error || { name: 'Error', message: String(e), stack: null }; }
  I.stopTimers();
  const vars = {}; for (const n of Object.keys(scopes)) vars[n] = scopes[n].toObject();
  const out = {
    error, tests: results.map(r => ({ name: r.name, passed: r.passed, skipped: r.skipped, error: r.error })), variables: vars,
    nextRequest: flow.nextSet ? { value: flow.next } : null, skipRequest: flow.skip, cookieChanges: cookieMut, errors: I.errors.slice(),
  };
  if (request) out.request = { name: request.name, method: request.method, url: request.url, headers: request.headers.all(), body: request.body.toJSON(), timeoutMs: request.timeoutMs, maxRedirects: request.maxRedirects };
  return out;
};

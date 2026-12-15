// Bruno `bru.*` / `req` / `res` / `test` / `expect` compatibility shim on top of the native lh API.
const I = globalThis.__lhi, lh = I.lh, g = globalThis;
const def = (n, v) => Object.defineProperty(g, n, { value: v, writable: true, configurable: true, enumerable: false });
const S = I.scopes;
const getPath = (o, p) => { const r = I.getPath(o, p); return r.exists ? r.value : undefined; };

// ---- req
const rq = lh.request;
const req = rq && {
  url: rq.url, method: rq.method, headers: rq.headers.toObject(), body: undefined, name: rq.name, timeout: rq.timeoutMs,
  getUrl: () => rq.url, setUrl: u => { rq.url = String(u); }, getMethod: () => rq.method, setMethod: m => { rq.method = String(m).toUpperCase(); },
  getName: () => rq.name, getAuthMode: () => (rq.auth && rq.auth.mode) || 'none',
  getHeader: k => rq.headers.get(k), getHeaders: () => rq.headers.toObject(), setHeader: (k, v) => rq.headers.set(k, v),
  setHeaders: h => { rq.headers.clear(); for (const [k, v] of Object.entries(h || {})) rq.headers.add(k, v); }, deleteHeader: k => rq.headers.remove(k),
  getBody() { const b = rq.body; if (b.mode === 'raw') { const t = b.raw || ''; if (/json/i.test(rq.headers.get('content-type') || b.contentType || '') || /^\s*[\[{]/.test(t)) { try { return JSON.parse(t); } catch { return t; } } return t; } if (b.mode === 'urlencoded') return Object.fromEntries(b.urlencoded.map(p => [p.key, p.value])); return undefined; },
  setBody(v) { rq.body.mode = 'raw'; rq.body.raw = typeof v === 'string' ? v : JSON.stringify(v); },
  setMaxRedirects: n => { rq.maxRedirects = n; }, setTimeout: n => { rq.timeoutMs = n; }, getTimeout: () => rq.timeoutMs,
  onFail: () => {}, setAuth: () => {},
};
if (req) { Object.defineProperty(req, 'url', { get: () => rq.url, set: v => { rq.url = String(v); }, enumerable: true }); Object.defineProperty(req, 'method', { get: () => rq.method, set: v => { rq.method = String(v).toUpperCase(); }, enumerable: true }); Object.defineProperty(req, 'headers', { get: () => rq.headers.toObject(), set: h => req.setHeaders(h), enumerable: true }); Object.defineProperty(req, 'body', { get: () => req.getBody(), set: v => req.setBody(v), enumerable: true }); }

// ---- res (callable: res('path.to.value'))
const lr = lh.response;
const res = lr && Object.assign(path => (path === undefined ? lr.json() : getPath(safeJson(), path)), {
  getStatus: () => lr.code, getStatusText: () => lr.status, getHeader: k => lr.headers.get(k), getHeaders: () => lr.headers.toObject(), getBody: () => safeJson(), getResponseTime: () => lr.responseTime, getSize: () => ({ body: lr.size, headers: 0, total: lr.size }),
  setBody(v) { lr._text = typeof v === 'string' ? v : JSON.stringify(v); lr._parsed = false; },
});
function safeJson() { try { return lr.json(); } catch { return lr.text(); } }
if (res) { Object.defineProperties(res, { status: { get: () => lr.code, enumerable: true }, statusText: { get: () => lr.status, enumerable: true }, headers: { get: () => lr.headers.toObject(), enumerable: true }, body: { get: safeJson, enumerable: true }, responseTime: { get: () => lr.responseTime, enumerable: true }, url: { get: () => (rq ? rq.url : ''), enumerable: true } }); }

// ---- bru
const interpolate = s => lh.interpolate(s);
const bru = {
  cwd: () => lh.env.collectionPath, getEnvName: () => lh.env.environmentName,
  getEnvVar: k => S.environment.get(k), setEnvVar: (k, v) => { S.environment.set(k, v); }, deleteEnvVar: k => S.environment.unset(k),
  getGlobalEnvVar: k => S.global.get(k), setGlobalEnvVar: (k, v) => { S.global.set(k, v); },
  getVar: k => S.local.get(k), setVar: (k, v) => { if (!/^[\w\-.]+$/.test(String(k))) throw new Error('Variable name must contain only alphanumeric characters, "-", "_", "."'); S.local.set(k, v); }, hasVar: k => S.local.has(k), deleteVar: k => S.local.unset(k), deleteAllVars: () => S.local.clear(),
  getCollectionVar: k => S.collection.get(k), setCollectionVar: (k, v) => { S.collection.set(k, v); },
  getProcessEnv: k => lh.env.processEnv[k], interpolate,
  setNextRequest: n => lh.execution.setNextRequest(n), sleep: ms => lh.sleep(ms), sendRequest: (r, cb) => lh.sendRequest(r, cb).then(x => (x ? { status: x.code, statusText: x.status, headers: x.headers.toObject(), data: safeParse(x) } : x)),
  runRequest: p => lh.runRequest(p).then(x => ({ status: x.code, statusText: x.status, headers: x.headers.toObject(), data: safeParse(x), responseTime: x.responseTime })),
  runner: { skipRequest: () => lh.execution.skipRequest(), stopExecution: () => lh.execution.setNextRequest(null), setNextRequest: n => lh.execution.setNextRequest(n) },
  setTimeout: () => {}, getTestResults: async () => ({}), getAssertionResults: async () => ({}), visualize: () => {},
};
function safeParse(x) { try { return x.json(); } catch { return x.text(); } }
def('bru', bru); if (req) def('req', req); if (res) def('res', res);
def('test', lh.test); def('expect', I.chai.expect); def('assert', I.chai.assert);
// Bruno bundles these by default in script scope
Object.defineProperty(g, '_', { get() { const v = require('lodash'); def('_', v); return v; }, set(v) { def('_', v); }, configurable: true, enumerable: false });

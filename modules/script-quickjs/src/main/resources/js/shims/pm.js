// Postman `pm.*` compatibility shim on top of the native lh API. Covers the documented, commonly used surface:
// pm.environment/globals/collectionVariables/variables/iterationData, pm.request, pm.response (+ .to.have/.to.be helpers),
// pm.test/expect, pm.sendRequest, pm.info, pm.cookies, pm.execution, legacy globals (postman, tests[], responseBody, ...).
const I = globalThis.__lhi, lh = I.lh, g = globalThis;
const def = (n, v) => Object.defineProperty(g, n, { value: v, writable: true, configurable: true, enumerable: false });
const lazy = (n, mod) => Object.defineProperty(g, n, { get() { const v = require(mod); def(n, v); return v; }, set(v) { def(n, v); }, configurable: true, enumerable: false });

class PmVars {
  constructor(scope) { this._s = scope; }
  get(k) { return this._s.get(k); } set(k, v, type) { this._s.set(k, v); } has(k) { return this._s.has(k); } unset(k) { this._s.unset(k); } clear() { this._s.clear(); }
  toObject() { return this._s.toObject(); } replaceIn(s) { return lh.interpolate(s); }
}
const variables = new PmVars(I.scopes.local); variables.get = k => lh.variables.get(k); variables.has = k => lh.variables.has(k); variables.toObject = () => lh.variables.toObject();
const environment = new PmVars(I.scopes.environment); environment.name = (lh.env && lh.env.environmentName) || '';
const collectionVariables = new PmVars(I.scopes.collection), globals = new PmVars(I.scopes.global);
const iterationData = { get: k => I.scopes.iterationData.get(k), has: k => I.scopes.iterationData.has(k), toObject: () => I.scopes.iterationData.toObject(), toJSON: () => I.scopes.iterationData.toObject(), unset: k => I.scopes.iterationData.unset(k), set: (k, v) => I.scopes.iterationData.set(k, v) };

// ---- request
class PmUrl {
  constructor(req) { this._r = req; }
  get _u() { try { return new URL(lh.interpolate(this._r.url)); } catch { return null; } }
  toString() { return this._r.url; } toJSON() { return this._r.url; }
  getHost() { const u = this._u; return u ? u.hostname : ''; } getPath() { const u = this._u; return u ? u.pathname : ''; } getPathWithQuery() { const u = this._u; return u ? u.pathname + u.search : ''; } getQueryString() { const u = this._u; return u ? u.search.replace(/^\?/, '') : ''; } getRemote() { const u = this._u; return u ? u.host : ''; }
  get host() { return this.getHost().split('.'); } get path() { return this.getPath().split('/').filter(Boolean); } get protocol() { const u = this._u; return u ? u.protocol.replace(':', '') : ''; } get port() { const u = this._u; return u ? u.port : ''; }
  get query() { const u = this._u; const self = this; const arr = u ? [...u.searchParams].map(([key, value]) => ({ key, value })) : []; arr.get = k => (arr.find(p => p.key === k) || {}).value; arr.has = k => arr.some(p => p.key === k); arr.add = p => { const x = new URL(self._r.url); x.searchParams.append(p.key, p.value); self._r.url = x.href; }; arr.remove = k => { const x = new URL(self._r.url); x.searchParams.delete(k); self._r.url = x.href; }; arr.toObject = () => Object.fromEntries(arr.map(p => [p.key, p.value])); return arr; }
  update(u) { this._r.url = String(u); }
}
const rq = lh.request;
const request = rq && {
  get url() { return new PmUrl(rq); }, set url(v) { rq.url = typeof v === 'string' ? v : (v && (v.raw || String(v))); },
  get method() { return rq.method; }, set method(v) { rq.method = String(v).toUpperCase(); }, headers: rq.headers, get body() { return rq.body; }, set body(v) { rq.body = Object.assign(rq.body, v); }, name: rq.name, auth: rq.auth,
  addHeader(h) { rq.headers.add(h); }, removeHeader(k) { rq.headers.remove(k); }, getHeaders(o) { return rq.headers.toObject(); },
  toJSON() { return { method: rq.method, url: rq.url, header: rq.headers.all(), body: rq.body.toJSON() }; },
};
// Postman's HeaderList is iterable via .each/.map; add Postman-style `forEach`, `reference`.
if (rq) rq.headers.forEach = rq.headers.each;

// ---- response
const lr = lh.response;
const STATUS = { 200: 'OK', 201: 'Created', 202: 'Accepted', 204: 'No Content', 301: 'Moved Permanently', 302: 'Found', 304: 'Not Modified', 400: 'Bad Request', 401: 'Unauthorized', 403: 'Forbidden', 404: 'Not Found', 405: 'Method Not Allowed', 409: 'Conflict', 422: 'Unprocessable Entity', 429: 'Too Many Requests', 500: 'Internal Server Error', 502: 'Bad Gateway', 503: 'Service Unavailable' };
const fail = m => { throw new I.AssertionError(m, { showDiff: false }); };
function responseTo(r, neg) {
  const ex = (cond, msg, nmsg) => { if (neg ? cond : !cond) fail(neg ? nmsg : msg); };
  const have = {
    status(v) { const ok = typeof v === 'number' ? r.code === v : String(r.status).toLowerCase() === String(v).toLowerCase(); ex(ok, `expected response to have status ${typeof v === 'number' ? 'code' : 'reason'} ${I.inspect(v)} but got ${typeof v === 'number' ? r.code : I.inspect(r.status)}`, `expected response to not have status ${typeof v === 'number' ? 'code' : 'reason'} ${I.inspect(v)}`); },
    header(k, v) { const has = r.headers.has(k); if (v === undefined) ex(has, `expected response to have header with key '${k}'`, `expected response to not have header with key '${k}'`); else ex(has && r.headers.get(k) === v, `expected response to have header ${k}: ${v}`, `expected response to not have header ${k}: ${v}`); },
    body(v) { const t = r.text(); if (v === undefined) ex(t.length > 0, 'expected response to have a body', 'expected response to not have a body'); else if (v instanceof RegExp) ex(v.test(t), `expected response body to match ${v}`, `expected response body to not match ${v}`); else ex(t === v, `expected response body to equal ${I.inspect(v)}`, `expected response body to not equal ${I.inspect(v)}`); },
    jsonBody(path, v) { let j; try { j = r.json(); } catch (e) { ex(false, 'expected response body to be JSON: ' + e.message, 'expected response body to not be JSON'); return; } if (path === undefined) return ex(true, '', 'expected response to not have a JSON body'); const got = I.getPath(j, path); if (v === undefined) ex(got.exists, `expected response JSON to have path '${path}'`, `expected response JSON to not have path '${path}'`); else ex(got.exists && I.deepEqual(got.value, v), `expected JSON at '${path}' to equal ${I.inspect(v)} but got ${I.inspect(got.value)}`, `expected JSON at '${path}' to not equal ${I.inspect(v)}`); },
    jsonSchema(schema) { const e = require('ajv').validate(schema, r.json()); ex(e.length === 0, 'expected response JSON to match schema: ' + e.map(x => x.instancePath + ' ' + x.message).join('; '), 'expected response JSON to not match schema'); },
    jsonSchemaUnused() {},
  };
  const code = (n, lbl) => { const ok = typeof n === 'function' ? n(r.code) : r.code === n; ex(ok, `expected response to be ${lbl} but got ${r.code}`, `expected response to not be ${lbl}`); };
  const be = {
    get ok() { code(200, 'ok (200)'); return be; }, get success() { code(c => c >= 200 && c < 300, 'successful (2XX)'); return be; }, get accepted() { code(202, 'accepted (202)'); return be; }, get badRequest() { code(400, 'bad request (400)'); return be; },
    get unauthorized() { code(401, 'unauthorized (401)'); return be; }, get forbidden() { code(403, 'forbidden (403)'); return be; }, get notFound() { code(404, 'not found (404)'); return be; }, get rateLimited() { code(429, 'rate limited (429)'); return be; },
    get error() { code(c => c >= 400 && c < 600, 'an error (4XX or 5XX)'); return be; }, get clientError() { code(c => c >= 400 && c < 500, 'a client error (4XX)'); return be; }, get serverError() { code(c => c >= 500 && c < 600, 'a server error (5XX)'); return be; },
    get info() { code(c => c >= 100 && c < 200, 'informational (1XX)'); return be; }, get redirection() { code(c => c >= 300 && c < 400, 'a redirection (3XX)'); return be; },
    get withBody() { ex(r.text().length > 0, 'expected response to have a body', 'expected response to not have a body'); return be; },
    get json() { let ok = true; try { r.json(); } catch { ok = false; } ex(ok, 'expected response body to be JSON', 'expected response body to not be JSON'); return be; },
  };
  const to = { have, be, get not() { return responseTo(r, !neg); } }; to.to = to; to.and = to;
  return to;
}
const response = lr && {
  code: lr.code, status: lr.status || STATUS[lr.code] || '', headers: lr.headers, responseTime: lr.responseTime, responseSize: lr.size, cookies: { get: n => { const c = (lr.cookies || []).find(x => x.name === n); return c ? c.value : undefined; }, has: n => (lr.cookies || []).some(x => x.name === n), toObject: () => Object.fromEntries((lr.cookies || []).map(x => [x.name, x.value])), all: () => lr.cookies || [] },
  json: r => lr.json(r), text: () => lr.text(), stream: lr.stream.bind(lr), size() { return { body: lr.size, header: 0, total: lr.size }; },
  get to() { return responseTo(lr, false); }, reason() { return this.status; }, toJSON() { return { code: this.code, status: this.status, header: lr.headers.all(), body: lr.text() }; },
};

// ---- pm object
const pm = {
  info: lh.info, environment, globals, collectionVariables, variables, iterationData, request, response, cookies: lh.cookies,
  test: Object.assign((n, f) => lh.test(n, f), { skip: n => lh.test.skip(n) }), expect: I.chai.expect,
  sendRequest(r, cb) {
    const spec = typeof r === 'string' ? { url: r } : Object.assign({}, r);
    if (spec.header && !spec.headers) spec.headers = Array.isArray(spec.header) ? spec.header : Object.entries(spec.header).map(([key, value]) => ({ key, value }));
    if (spec.url && typeof spec.url === 'object') spec.url = spec.url.raw || String(spec.url);
    if (spec.body && spec.body.mode === 'formdata') throw new Error('pm.sendRequest: formdata bodies are not supported');
    const p = lh.sendRequest(spec).then(res => adaptRes(res));
    if (cb) { p.then(res => { try { cb(null, res); } catch (e) { I.errors.push(I.errString(e)); } }, err => { try { cb(err); } catch (e) { I.errors.push(I.errString(e)); } }); return p.then(() => {}, () => {}); }
    return p;
  },
  execution: { setNextRequest: lh.execution.setNextRequest, skipRequest: lh.execution.skipRequest, location: lh.execution.location }, visualizer: { set() {}, clear() {} },
  require: n => require(n), vault: { get: async () => undefined, set: async () => {}, unset: async () => {} },
};
function adaptRes(res) { return { code: res.code, status: res.status, headers: res.headers, responseTime: res.responseTime, json: r => res.json(r), text: () => res.text(), stream: res.stream.bind(res), size: () => ({ body: res.size, header: 0, total: res.size }), to: responseTo(res, false), cookies: { get: () => undefined, has: () => false, toObject: () => ({}) } }; }
def('pm', pm);

// ---- legacy Postman sandbox globals
const postman = {
  setEnvironmentVariable: (k, v) => environment.set(k, v), getEnvironmentVariable: k => environment.get(k), clearEnvironmentVariable: k => environment.unset(k), clearEnvironmentVariables: () => environment.clear(),
  setGlobalVariable: (k, v) => globals.set(k, v), getGlobalVariable: k => globals.get(k), clearGlobalVariable: k => globals.unset(k), clearGlobalVariables: () => globals.clear(),
  setNextRequest: n => lh.execution.setNextRequest(n), getResponseHeader: k => lr && lr.headers.get(k), getResponseCookie: k => (response && response.cookies.get(k)),
};
def('postman', postman); def('environment', environment.toObject()); def('globals', globals.toObject());
if (lr) { def('responseBody', lr.text()); def('responseCode', { code: lr.code, name: response.status, detail: response.status }); def('responseTime', lr.responseTime); def('responseHeaders', lr.headers.toObject());
  Object.defineProperty(g, 'tests', { value: new Proxy({}, { set(t, k, v) { lh.test(String(k), () => { if (!v) throw new I.AssertionError('expected tests["' + String(k) + '"] to be truthy', { showDiff: false }); }); t[k] = v; return true; } }), configurable: true, writable: true, enumerable: false }); }
def('data', iterationData.toObject()); def('iteration', lh.info.iteration);
def('xml2Json', s => { let r; require('xml2js').parseString(s, { explicitArray: false, trim: true }, (e, x) => { r = x; }); return r; });
for (const [n, m] of [['_', 'lodash'], ['CryptoJS', 'crypto-js'], ['tv4', 'tv4'], ['moment', 'dayjs']]) lazy(n, m);
lazy('Ajv', 'ajv');

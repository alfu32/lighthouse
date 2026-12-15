// Lighthouse script bootstrap: polyfills (timers, URL, TextEncoder/Decoder, Buffer, atob/btoa, fetch, crypto).
// Plain ES2023, no external dependencies. Runs inside QuickJS; host access only through __lhi.H.
const I = globalThis.__lhi, H = I.H, g = globalThis;
const def = (name, v) => Object.defineProperty(g, name, { value: v, writable: true, configurable: true, enumerable: false });
I.errors = [];
I.errString = e => (e && e.name ? e.name + ': ' + e.message + (e.stack ? '\n' + e.stack : '') : String(e));

// ---------------------------------------------------------------- console extras
(() => {
  const base = g.console; let indent = '';
  const orig = {}; for (const l of ['log', 'info', 'warn', 'error', 'debug']) orig[l] = base[l];
  const wrap = lvl => (...a) => { const f = orig[lvl]; if (!indent) return f(...a); f(indent + a.map(x => typeof x === 'string' ? x : (() => { try { return JSON.stringify(x); } catch { return String(x); } })()).join(' ')); };
  for (const l of ['log', 'info', 'warn', 'error', 'debug']) base[l] = wrap(l);
  const timers = new Map();
  base.group = (...a) => { if (a.length) base.log(...a); indent += '  '; };
  base.groupEnd = () => { indent = indent.slice(2); };
  base.dir = (o) => base.log(o);
  base.trace = (...a) => base.log('Trace:', ...a);
  base.assert = (c, ...a) => { if (!c) base.error('Assertion failed' + (a.length ? ':' : ''), ...a); };
  base.time = (l = 'default') => { timers.set(l, Date.now()); };
  base.timeEnd = (l = 'default') => { if (timers.has(l)) { base.log(`${l}: ${Date.now() - timers.get(l)}ms`); timers.delete(l); } };
  base.table = (data) => {
    if (data === null || typeof data !== 'object') return base.log(data);
    const rows = Array.isArray(data) ? data.map((v, i) => [String(i), v]) : Object.entries(data);
    const cols = new Set(); let hasVal = false;
    for (const [, v] of rows) { if (v && typeof v === 'object') Object.keys(v).forEach(k => cols.add(k)); else hasVal = true; }
    const head = ['(index)', ...cols, ...(hasVal ? ['Values'] : [])];
    const cell = v => (typeof v === 'string' ? `'${v}'` : v === undefined ? '' : (typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v)));
    const body = rows.map(([k, v]) => [k, ...[...cols].map(c => (v && typeof v === 'object' ? cell(v[c]) : '')), ...(hasVal ? [v && typeof v === 'object' ? '' : cell(v)] : [])]);
    const w = head.map((h, i) => Math.max(h.length, ...body.map(r => r[i].length)));
    const line = r => '| ' + r.map((c, i) => c.padEnd(w[i])).join(' | ') + ' |';
    base.log([line(head), '|' + w.map(x => '-'.repeat(x + 2)).join('|') + '|', ...body.map(line)].join('\n'));
  };
})();

// ---------------------------------------------------------------- timers (bounded, host-driven)
(() => {
  const MAX_TIMERS = 200, MAX_DELAY = 30000, MAX_TICKS = 1000;
  let tid = 0, count = 0; const live = new Map(); const pending = new Set();
  const add = (fn, ms, args, repeat) => {
    if (typeof fn !== 'function') throw new TypeError('The "callback" argument must be of type function');
    if (++count > MAX_TIMERS) throw new Error('Too many timers (limit ' + MAX_TIMERS + ' per script run)');
    ms = Math.max(0, Math.min(Number(ms) || 0, MAX_DELAY));
    const id = ++tid, t = { cancelled: false, ticks: 0 }; live.set(id, t);
    const tick = () => {
      const p = H.sleep(id, ms).then(() => {
        if (t.cancelled) return;
        try { fn(...args); } catch (e) { I.errors.push(I.errString(e)); }
        if (repeat && !t.cancelled && ++t.ticks < MAX_TICKS) return tick();
        live.delete(id);
      }, () => {});
      if (!repeat) { pending.add(p); p.then(() => pending.delete(p)); }
      return p;
    };
    tick();
    return id;
  };
  const clear = id => { const t = live.get(id); if (t) { t.cancelled = true; live.delete(id); H.cancel(id).catch(() => {}); } };
  def('setTimeout', (fn, ms, ...a) => add(fn, ms, a, false));
  def('setInterval', (fn, ms, ...a) => add(fn, Math.max(1, ms), a, true));
  def('setImmediate', (fn, ...a) => add(fn, 0, a, false));
  def('clearTimeout', clear); def('clearInterval', clear); def('clearImmediate', clear);
  def('queueMicrotask', fn => { Promise.resolve().then(fn).catch(e => I.errors.push(I.errString(e))); });
  I.drainTimers = async () => { while (pending.size) await Promise.all([...pending]); };
  I.stopTimers = () => { for (const [id, t] of live) { t.cancelled = true; } live.clear(); };
  def('performance', { now: () => Date.now() - I.startedAt, timeOrigin: I.startedAt });
})();

// ---------------------------------------------------------------- structuredClone
def('structuredClone', function sc(v, seen = new Map()) {
  if (v === null || typeof v !== 'object') { if (typeof v === 'function' || typeof v === 'symbol') throw new Error('DataCloneError: value could not be cloned'); return v; }
  if (seen.has(v)) return seen.get(v);
  let r;
  if (v instanceof Date) r = new Date(v.getTime());
  else if (v instanceof RegExp) r = new RegExp(v.source, v.flags);
  else if (v instanceof Map) { r = new Map(); seen.set(v, r); v.forEach((x, k) => r.set(sc(k, seen), sc(x, seen))); return r; }
  else if (v instanceof Set) { r = new Set(); seen.set(v, r); v.forEach(x => r.add(sc(x, seen))); return r; }
  else if (ArrayBuffer.isView(v)) r = new v.constructor(v);
  else if (v instanceof ArrayBuffer) r = v.slice(0);
  else if (Array.isArray(v)) { r = []; seen.set(v, r); v.forEach((x, i) => { r[i] = sc(x, seen); }); return r; }
  else { r = {}; seen.set(v, r); for (const k of Object.keys(v)) r[k] = sc(v[k], seen); return r; }
  seen.set(v, r); return r;
});

// ---------------------------------------------------------------- base64
const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
const B64R = new Int16Array(256).fill(-1); for (let i = 0; i < 64; i++) B64R[B64.charCodeAt(i)] = i;
function b64enc(bytes, url) {
  let o = '', i = 0; const n = bytes.length;
  for (; i + 2 < n; i += 3) { const x = (bytes[i] << 16) | (bytes[i + 1] << 8) | bytes[i + 2]; o += B64[x >> 18] + B64[(x >> 12) & 63] + B64[(x >> 6) & 63] + B64[x & 63]; }
  if (i + 1 === n) { const x = bytes[i] << 16; o += B64[x >> 18] + B64[(x >> 12) & 63] + '=='; }
  else if (i + 2 === n) { const x = (bytes[i] << 16) | (bytes[i + 1] << 8); o += B64[x >> 18] + B64[(x >> 12) & 63] + B64[(x >> 6) & 63] + '='; }
  return url ? o.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '') : o;
}
function b64dec(s, strict) {
  s = String(s).replace(/-/g, '+').replace(/_/g, '/'); if (!strict) s = s.replace(/[\s=]+/g, ''); else s = s.replace(/[\t\n\f\r ]+/g, '');
  const out = []; let acc = 0, bits = 0;
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i); if (c === 61) break; const v = c < 256 ? B64R[c] : -1;
    if (v < 0) { if (strict) throw Object.assign(new Error('The string to be decoded is not correctly encoded.'), { name: 'InvalidCharacterError' }); continue; }
    acc = (acc << 6) | v; bits += 6; if (bits >= 8) { bits -= 8; out.push((acc >> bits) & 255); acc &= (1 << bits) - 1; }
  }
  return Uint8Array.from(out);
}
def('btoa', s => { s = String(s); const b = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) { const c = s.charCodeAt(i); if (c > 255) throw Object.assign(new Error('Invalid character'), { name: 'InvalidCharacterError' }); b[i] = c; } return b64enc(b); });
def('atob', s => { const b = b64dec(s, true); let o = ''; for (let i = 0; i < b.length; i++) o += String.fromCharCode(b[i]); return o; });
I.b64enc = b64enc; I.b64dec = b64dec;

// ---------------------------------------------------------------- TextEncoder / TextDecoder (UTF-8)
function utf8enc(s) {
  s = String(s); const out = [];
  for (let i = 0; i < s.length; i++) {
    let c = s.charCodeAt(i);
    if (c >= 0xD800 && c <= 0xDBFF && i + 1 < s.length) { const d = s.charCodeAt(i + 1); if (d >= 0xDC00 && d <= 0xDFFF) { c = 0x10000 + ((c - 0xD800) << 10) + (d - 0xDC00); i++; } else c = 0xFFFD; }
    else if (c >= 0xD800 && c <= 0xDFFF) c = 0xFFFD;
    if (c < 0x80) out.push(c);
    else if (c < 0x800) out.push(0xC0 | (c >> 6), 0x80 | (c & 63));
    else if (c < 0x10000) out.push(0xE0 | (c >> 12), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63));
    else out.push(0xF0 | (c >> 18), 0x80 | ((c >> 12) & 63), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63));
  }
  return Uint8Array.from(out);
}
function utf8dec(b) {
  let o = '', i = 0; const n = b.length;
  const cp = c => { if (c > 0xFFFF) { c -= 0x10000; return String.fromCharCode(0xD800 + (c >> 10), 0xDC00 + (c & 1023)); } return String.fromCharCode(c); };
  while (i < n) {
    const c = b[i];
    if (c < 0x80) { o += String.fromCharCode(c); i++; continue; }
    let need = 0, min = 0, v = 0;
    if (c >= 0xC2 && c <= 0xDF) { need = 1; v = c & 31; min = 0x80; } else if (c >= 0xE0 && c <= 0xEF) { need = 2; v = c & 15; min = 0x800; } else if (c >= 0xF0 && c <= 0xF4) { need = 3; v = c & 7; min = 0x10000; }
    else { o += '�'; i++; continue; }
    let j = 1, ok = true;
    for (; j <= need; j++) { const d = b[i + j]; if (d === undefined || (d & 0xC0) !== 0x80) { ok = false; break; } v = (v << 6) | (d & 63); }
    if (!ok || v < min || v > 0x10FFFF || (v >= 0xD800 && v <= 0xDFFF)) { o += '�'; i += Math.max(1, j); continue; }
    o += cp(v); i += need + 1;
  }
  return o;
}
I.utf8enc = utf8enc; I.utf8dec = utf8dec;
def('TextEncoder', class TextEncoder { get encoding() { return 'utf-8'; } encode(s = '') { return utf8enc(s); } encodeInto(s, dest) { const e = utf8enc(s), n = Math.min(e.length, dest.length); dest.set(e.subarray(0, n)); return { read: s.length, written: n }; } });
def('TextDecoder', class TextDecoder {
  constructor(label = 'utf-8', opts = {}) {
    const l = String(label).toLowerCase().trim();
    if (!['utf-8', 'utf8', 'unicode-1-1-utf-8', 'latin1', 'iso-8859-1', 'ascii', 'us-ascii', 'windows-1252', 'utf-16le'].includes(l)) throw new RangeError(`The "${label}" encoding is not supported`);
    this.encoding = l.startsWith('utf-16') ? 'utf-16le' : (l.startsWith('utf') || l.startsWith('unicode') ? 'utf-8' : 'windows-1252'); this.fatal = !!opts.fatal; this.ignoreBOM = !!opts.ignoreBOM;
  }
  decode(buf) {
    if (buf === undefined) return '';
    const b = buf instanceof ArrayBuffer ? new Uint8Array(buf) : new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength);
    if (this.encoding === 'utf-16le') { let o = ''; for (let i = 0; i + 1 < b.length; i += 2) o += String.fromCharCode(b[i] | (b[i + 1] << 8)); return o; }
    if (this.encoding === 'windows-1252') { let o = ''; for (let i = 0; i < b.length; i++) o += String.fromCharCode(b[i]); return o; }
    let s = utf8dec(b); if (!this.ignoreBOM && s.charCodeAt(0) === 0xFEFF) s = s.slice(1);
    if (this.fatal && s.includes('�')) throw new TypeError('The encoded data was not valid for encoding utf-8');
    return s;
  }
});

// ---------------------------------------------------------------- URLSearchParams / URL
const formEnc = s => encodeURIComponent(s).replace(/%20/g, '+').replace(/[!'()~]/g, c => '%' + c.charCodeAt(0).toString(16).toUpperCase());
const formDec = s => { s = s.replace(/\+/g, ' '); try { return decodeURIComponent(s); } catch { return s.replace(/%([0-9a-fA-F]{2})/g, (m, h) => String.fromCharCode(parseInt(h, 16))); } };
class URLSearchParams {
  #l = []; _cb = null;
  constructor(init) {
    if (init == null) return;
    if (init instanceof URLSearchParams) this.#l = init.#l.map(p => [...p]);
    else if (typeof init === 'string') this.#parse(init);
    else if (typeof init[Symbol.iterator] === 'function') for (const p of init) { if (p.length !== 2) throw new TypeError('Each query pair must be an iterable [name, value] tuple'); this.#l.push([String(p[0]), String(p[1])]); }
    else for (const k of Object.keys(init)) this.#l.push([k, String(init[k])]);
  }
  #parse(s) { this.#l = []; if (s[0] === '?') s = s.slice(1); for (const part of s.split('&')) { if (!part) continue; const i = part.indexOf('='); this.#l.push(i < 0 ? [formDec(part), ''] : [formDec(part.slice(0, i)), formDec(part.slice(i + 1))]); } }
  _set(s) { this.#parse(s); }
  #u() { if (this._cb) this._cb(this.toString()); }
  append(k, v) { this.#l.push([String(k), String(v)]); this.#u(); }
  delete(k) { this.#l = this.#l.filter(p => p[0] !== k); this.#u(); }
  get(k) { const p = this.#l.find(p => p[0] === k); return p ? p[1] : null; }
  getAll(k) { return this.#l.filter(p => p[0] === k).map(p => p[1]); }
  has(k) { return this.#l.some(p => p[0] === k); }
  set(k, v) { k = String(k); v = String(v); const i = this.#l.findIndex(p => p[0] === k); if (i < 0) this.#l.push([k, v]); else { this.#l[i][1] = v; this.#l = this.#l.filter((p, j) => j <= i || p[0] !== k); } this.#u(); }
  sort() { this.#l.sort((a, b) => (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0)); this.#u(); }
  forEach(f, t) { for (const [k, v] of this.#l) f.call(t, v, k, this); }
  keys() { return this.#l.map(p => p[0])[Symbol.iterator](); }
  values() { return this.#l.map(p => p[1])[Symbol.iterator](); }
  entries() { return this.#l.map(p => [...p])[Symbol.iterator](); }
  [Symbol.iterator]() { return this.entries(); }
  get size() { return this.#l.length; }
  toString() { return this.#l.map(([k, v]) => formEnc(k) + '=' + formEnc(v)).join('&'); }
}
const SPECIAL = { 'http:': '80', 'https:': '443', 'ws:': '80', 'wss:': '443', 'ftp:': '21', 'file:': '' };
const URL_RE = /^([a-zA-Z][a-zA-Z0-9+.\-]*):(?:\/\/(?:([^:@\/?#]*)(?::([^@\/?#]*))?@)?(\[[^\]]*\]|[^:\/?#]*)(?::(\d*))?)?([^?#]*)(\?[^#]*)?(#.*)?$/;
const normPath = p => { const out = []; for (const seg of p.split('/')) { if (seg === '..') { if (out.length > 1) out.pop(); } else if (seg !== '.') out.push(seg); } let r = out.join('/'); if (/\/\.\.?$/.test(p)) r += '/'; return r; };
const pctPath = s => s.replace(/[^\x21-\x7E]|["<>`{}]/g, c => encodeURIComponent(c)).replace(/%25([0-9A-Fa-f]{2})/g, '%$1');
class URL {
  #p = {}; #sp = new URLSearchParams();
  constructor(url, base) {
    url = String(url).trim();
    let m = URL_RE.exec(url);
    if (!m) {
      if (base === undefined) throw new TypeError(`Invalid URL: ${url}`);
      const b = base instanceof URL ? base : new URL(base);
      let path, search = '', hash = '';
      let rest = url; const hi = rest.indexOf('#'); if (hi >= 0) { hash = rest.slice(hi); rest = rest.slice(0, hi); } const qi = rest.indexOf('?'); if (qi >= 0) { search = rest.slice(qi); rest = rest.slice(0, qi); }
      if (url.startsWith('//')) return new URL(b.protocol + url);
      if (rest === '') { path = b.pathname; if (qi < 0) search = b.search; }
      else if (rest[0] === '/') path = rest;
      else path = b.pathname.replace(/[^\/]*$/, '') + rest;
      m = URL_RE.exec(b.protocol + '//' + (b.username ? b.username + (b.password ? ':' + b.password : '') + '@' : '') + b.host + normPath(path) + search + hash);
      if (!m) throw new TypeError(`Invalid URL: ${url}`);
    }
    const proto = m[1].toLowerCase() + ':'; const special = proto in SPECIAL;
    if (special && proto !== 'file:' && !m[4]) throw new TypeError(`Invalid URL: ${url}`);
    let port = m[5] || ''; if (SPECIAL[proto] === port) port = '';
    if (port && +port > 65535) throw new TypeError(`Invalid URL: ${url}`);
    let path = m[6] || ''; if (special) { path = normPath(path.replace(/\\/g, '/')); if (!path.startsWith('/')) path = '/' + path; }
    this.#p = { protocol: proto, username: m[2] || '', password: m[3] || '', hostname: (m[4] || '').toLowerCase(), port, pathname: pctPath(path), search: m[7] && m[7] !== '?' ? pctPath(m[7]) : '', hash: m[8] && m[8] !== '#' ? pctPath(m[8]) : '' };
    this.#sp._set(this.#p.search); this.#sp._cb = s => { this.#p.search = s ? '?' + s : ''; };
  }
  static canParse(u, b) { try { new URL(u, b); return true; } catch { return false; } }
  get protocol() { return this.#p.protocol; } set protocol(v) { v = String(v).replace(/:?$/, ':'); this.#p.protocol = v.toLowerCase(); }
  get username() { return this.#p.username; } set username(v) { this.#p.username = String(v); }
  get password() { return this.#p.password; } set password(v) { this.#p.password = String(v); }
  get hostname() { return this.#p.hostname; } set hostname(v) { this.#p.hostname = String(v).toLowerCase(); }
  get port() { return this.#p.port; } set port(v) { v = String(v); this.#p.port = SPECIAL[this.#p.protocol] === v ? '' : v; }
  get host() { return this.#p.hostname + (this.#p.port ? ':' + this.#p.port : ''); } set host(v) { const [h, p] = String(v).split(':'); this.hostname = h; if (p !== undefined) this.port = p; }
  get origin() { return this.#p.protocol in SPECIAL && this.#p.protocol !== 'file:' ? this.#p.protocol + '//' + this.host : 'null'; }
  get pathname() { return this.#p.pathname; } set pathname(v) { v = String(v); this.#p.pathname = pctPath(v.startsWith('/') ? v : '/' + v); }
  get search() { return this.#p.search; } set search(v) { v = String(v); this.#p.search = v && v !== '?' ? (v[0] === '?' ? v : '?' + v) : ''; this.#sp._set(this.#p.search); }
  get hash() { return this.#p.hash; } set hash(v) { v = String(v); this.#p.hash = v && v !== '#' ? (v[0] === '#' ? v : '#' + v) : ''; }
  get searchParams() { return this.#sp; }
  get href() { const p = this.#p; const auth = p.username ? p.username + (p.password ? ':' + p.password : '') + '@' : ''; return p.protocol + (p.hostname || p.protocol === 'file:' ? '//' : '') + auth + this.host + p.pathname + p.search + p.hash; }
  set href(v) { const u = new URL(v); this.#p = u.#p; this.#sp = u.#sp; this.#sp._cb = s => { this.#p.search = s ? '?' + s : ''; }; }
  toString() { return this.href; } toJSON() { return this.href; }
}
def('URLSearchParams', URLSearchParams); def('URL', URL);

// ---------------------------------------------------------------- Buffer (Node subset)
const normEnc = e => { e = String(e || 'utf8').toLowerCase(); if (e === 'utf-8') return 'utf8'; if (e === 'binary') return 'latin1'; if (e === 'ucs2' || e === 'ucs-2' || e === 'utf-16le') return 'utf16le'; return e; };
class Buffer extends Uint8Array {
  static from(v, enc, len) {
    if (typeof v === 'string') {
      enc = normEnc(enc); let b;
      if (enc === 'utf8') b = utf8enc(v);
      else if (enc === 'hex') { if (v.length % 2) v = v.slice(0, -1); const o = []; for (let i = 0; i < v.length; i += 2) { const x = parseInt(v.substr(i, 2), 16); if (Number.isNaN(x)) break; o.push(x); } b = Uint8Array.from(o); }
      else if (enc === 'base64' || enc === 'base64url') b = b64dec(v);
      else if (enc === 'ascii' || enc === 'latin1') { b = new Uint8Array(v.length); for (let i = 0; i < v.length; i++) b[i] = v.charCodeAt(i) & 255; }
      else if (enc === 'utf16le') { b = new Uint8Array(v.length * 2); for (let i = 0; i < v.length; i++) { const c = v.charCodeAt(i); b[2 * i] = c & 255; b[2 * i + 1] = c >> 8; } }
      else throw new TypeError('Unknown encoding: ' + enc);
      const r = new Buffer(b.length); r.set(b); return r;
    }
    if (v instanceof ArrayBuffer) return new Buffer(v, enc || 0, len);
    if (ArrayBuffer.isView(v)) { const r = new Buffer(v.length); r.set(v instanceof Uint8Array ? v : Array.from(v)); return r; }
    if (Array.isArray(v)) { const r = new Buffer(v.length); v.forEach((x, i) => { r[i] = x; }); return r; }
    if (v && v.type === 'Buffer' && Array.isArray(v.data)) return Buffer.from(v.data);
    throw new TypeError('The first argument must be of type string, Buffer, ArrayBuffer, Array, or Array-like Object.');
  }
  static alloc(n, fill = 0, enc) { const b = new Buffer(n); if (typeof fill === 'string') { const f = Buffer.from(fill, enc); if (f.length) for (let i = 0; i < n; i++) b[i] = f[i % f.length]; } else if (fill) b.fill(fill); return b; }
  static allocUnsafe(n) { return new Buffer(n); }
  static isBuffer(b) { return b instanceof Buffer; }
  static isEncoding(e) { return ['utf8', 'hex', 'base64', 'base64url', 'ascii', 'latin1', 'utf16le'].includes(normEnc(e)); }
  static byteLength(s, enc) { return typeof s === 'string' ? Buffer.from(s, enc).length : s.byteLength; }
  static concat(list, total) { total ??= list.reduce((a, b) => a + b.length, 0); const r = new Buffer(total); let o = 0; for (const b of list) { if (o >= total) break; r.set(b.subarray(0, total - o), o); o += b.length; } return r; }
  static compare(a, b) { return a.compare(b); }
  toString(enc, s = 0, e = this.length) {
    enc = normEnc(enc); const b = this.subarray(s, e);
    if (enc === 'utf8') return utf8dec(b);
    if (enc === 'hex') { let o = ''; for (let i = 0; i < b.length; i++) o += (b[i] < 16 ? '0' : '') + b[i].toString(16); return o; }
    if (enc === 'base64') return b64enc(b); if (enc === 'base64url') return b64enc(b, true);
    if (enc === 'ascii') { let o = ''; for (let i = 0; i < b.length; i++) o += String.fromCharCode(b[i] & 127); return o; }
    if (enc === 'latin1') { let o = ''; for (let i = 0; i < b.length; i++) o += String.fromCharCode(b[i]); return o; }
    if (enc === 'utf16le') { let o = ''; for (let i = 0; i + 1 < b.length; i += 2) o += String.fromCharCode(b[i] | (b[i + 1] << 8)); return o; }
    throw new TypeError('Unknown encoding: ' + enc);
  }
  toJSON() { return { type: 'Buffer', data: Array.from(this) }; }
  equals(o) { if (this.length !== o.length) return false; for (let i = 0; i < this.length; i++) if (this[i] !== o[i]) return false; return true; }
  compare(o) { const n = Math.min(this.length, o.length); for (let i = 0; i < n; i++) if (this[i] !== o[i]) return this[i] < o[i] ? -1 : 1; return this.length === o.length ? 0 : this.length < o.length ? -1 : 1; }
  slice(s, e) { return this.subarray(s, e); }
  indexOf(v, from = 0, enc) { if (typeof v === 'number') return super.indexOf(v, from); const n = typeof v === 'string' ? Buffer.from(v, enc) : v; outer: for (let i = from; i <= this.length - n.length; i++) { for (let j = 0; j < n.length; j++) if (this[i + j] !== n[j]) continue outer; return i; } return -1; }
  includes(v, from, enc) { return this.indexOf(v, from, enc) !== -1; }
  write(str, off = 0, len, enc) { if (typeof off === 'string') { enc = off; off = 0; } const b = Buffer.from(str, enc); const n = Math.min(b.length, len ?? Infinity, this.length - off); this.set(b.subarray(0, n), off); return n; }
  readUInt8(o = 0) { return this[o]; } readInt8(o = 0) { return (this[o] << 24) >> 24; }
  readUInt16BE(o = 0) { return (this[o] << 8) | this[o + 1]; } readUInt16LE(o = 0) { return this[o] | (this[o + 1] << 8); }
  readInt16BE(o = 0) { return (this.readUInt16BE(o) << 16) >> 16; } readInt16LE(o = 0) { return (this.readUInt16LE(o) << 16) >> 16; }
  readUInt32BE(o = 0) { return ((this[o] * 0x1000000) + ((this[o + 1] << 16) | (this[o + 2] << 8) | this[o + 3])); } readUInt32LE(o = 0) { return ((this[o + 3] * 0x1000000) + ((this[o + 2] << 16) | (this[o + 1] << 8) | this[o])); }
  readInt32BE(o = 0) { return (this[o] << 24) | (this[o + 1] << 16) | (this[o + 2] << 8) | this[o + 3]; } readInt32LE(o = 0) { return (this[o + 3] << 24) | (this[o + 2] << 16) | (this[o + 1] << 8) | this[o]; }
  writeUInt8(v, o = 0) { this[o] = v; return o + 1; } writeInt8(v, o = 0) { this[o] = v; return o + 1; }
  writeUInt16BE(v, o = 0) { this[o] = v >> 8; this[o + 1] = v; return o + 2; } writeUInt16LE(v, o = 0) { this[o] = v; this[o + 1] = v >> 8; return o + 2; }
  writeUInt32BE(v, o = 0) { this[o] = v >>> 24; this[o + 1] = v >>> 16; this[o + 2] = v >>> 8; this[o + 3] = v; return o + 4; } writeUInt32LE(v, o = 0) { this[o] = v; this[o + 1] = v >>> 8; this[o + 2] = v >>> 16; this[o + 3] = v >>> 24; return o + 4; }
  writeInt32BE(v, o = 0) { return this.writeUInt32BE(v >>> 0, o); } writeInt32LE(v, o = 0) { return this.writeUInt32LE(v >>> 0, o); }
}
for (const n of ['UInt8', 'UInt16BE', 'UInt16LE', 'UInt32BE', 'UInt32LE']) { Buffer.prototype['readUint' + n.slice(4)] = Buffer.prototype['readUInt' + n.slice(4)]; Buffer.prototype['writeUint' + n.slice(4)] = Buffer.prototype['writeUInt' + n.slice(4)]; }
def('Buffer', Buffer); I.Buffer = Buffer;

// ---------------------------------------------------------------- crypto (random + subtle via host)
(() => {
  const pool = I.ctx.entropy || []; let pi = 0; let s = [0x9E3779B9, 0x243F6A88, 0xB7E15162, 0xDEADBEEF];
  for (let i = 0; i < pool.length; i++) s[i & 3] = (s[i & 3] ^ ((pool[i] & 255) << ((i >> 2) & 3) * 8)) >>> 0;
  const rotl = (x, k) => ((x << k) | (x >>> (32 - k))) >>> 0;
  const next = () => { const r = (Math.imul(rotl(Math.imul(s[1], 5) >>> 0, 7), 9)) >>> 0; const t = (s[1] << 9) >>> 0; s[2] ^= s[0]; s[3] ^= s[1]; s[1] ^= s[2]; s[0] ^= s[3]; s[2] ^= t; s[3] = rotl(s[3], 11); s = s.map(x => x >>> 0); return r; };
  const byte = () => { if (pi < pool.length) return pool[pi++] & 255; return (next() ^ Math.floor(Math.random() * 4294967296)) & 255; };
  I.randomBytes = n => { const b = new Uint8Array(n); for (let i = 0; i < n; i++) b[i] = byte(); return b; };
  const toBytes = d => d instanceof ArrayBuffer ? new Uint8Array(d) : new Uint8Array(d.buffer, d.byteOffset, d.byteLength);
  const algName = a => String(typeof a === 'string' ? a : a.name).toUpperCase().replace('SHA', 'SHA-').replace('SHA--', 'SHA-');
  const toAB = u8 => u8.buffer.slice(u8.byteOffset, u8.byteOffset + u8.byteLength);
  const subtle = {
    async digest(alg, data) { return toAB(b64dec(await H.digest(algName(alg), b64enc(toBytes(data))))); },
    async importKey(fmt, key, alg, ext, usages) { if (fmt !== 'raw') throw new Error('subtle.importKey: only "raw" format is supported'); return { type: 'secret', algorithm: { name: 'HMAC', hash: { name: algName(alg.hash || 'SHA-256') } }, extractable: !!ext, usages, _raw: b64enc(toBytes(key)) }; },
    async sign(alg, key, data) { if (!key._raw) throw new Error('subtle.sign: unsupported key'); return toAB(b64dec(await H.hmac(key.algorithm.hash.name, key._raw, b64enc(toBytes(data))))); },
    async verify(alg, key, sig, data) { const e = new Uint8Array(await subtle.sign(alg, key, data)), a = toBytes(sig); if (e.length !== a.length) return false; let d = 0; for (let i = 0; i < e.length; i++) d |= e[i] ^ a[i]; return d === 0; },
  };
  const uuid4 = () => { const b = I.randomBytes(16); b[6] = (b[6] & 15) | 64; b[8] = (b[8] & 63) | 128; const h = Array.from(b, x => (x < 16 ? '0' : '') + x.toString(16)).join(''); return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`; };
  I.uuid4 = uuid4;
  def('crypto', { subtle, getRandomValues(a) { const b = I.randomBytes(a.byteLength); new Uint8Array(a.buffer, a.byteOffset, a.byteLength).set(b); return a; }, randomUUID: uuid4 });
})();

// ---------------------------------------------------------------- Headers / Response / fetch (host-backed)
class Headers {
  #m = new Map();
  constructor(init) { if (init) { if (init instanceof Headers) init.forEach((v, k) => this.append(k, v)); else if (Array.isArray(init)) for (const [k, v] of init) this.append(k, v); else for (const k of Object.keys(init)) this.append(k, init[k]); } }
  append(k, v) { k = String(k).toLowerCase(); v = String(v); this.#m.set(k, this.#m.has(k) ? this.#m.get(k) + ', ' + v : v); }
  set(k, v) { this.#m.set(String(k).toLowerCase(), String(v)); } get(k) { const v = this.#m.get(String(k).toLowerCase()); return v === undefined ? null : v; }
  has(k) { return this.#m.has(String(k).toLowerCase()); } delete(k) { this.#m.delete(String(k).toLowerCase()); }
  forEach(f, t) { for (const [k, v] of this.#m) f.call(t, v, k, this); }
  keys() { return this.#m.keys(); } values() { return this.#m.values(); } entries() { return this.#m.entries(); } [Symbol.iterator]() { return this.#m.entries(); }
}
class Response {
  #bytes; #used = false;
  constructor(body, init = {}) { this.#bytes = body == null ? new Uint8Array(0) : typeof body === 'string' ? utf8enc(body) : ArrayBuffer.isView(body) ? new Uint8Array(body.buffer, body.byteOffset, body.byteLength) : body instanceof ArrayBuffer ? new Uint8Array(body) : utf8enc(String(body)); this.status = init.status ?? 200; this.statusText = init.statusText ?? ''; this.headers = new Headers(init.headers); this.url = init.url || ''; this.redirected = false; this.type = 'basic'; }
  get ok() { return this.status >= 200 && this.status < 300; } get bodyUsed() { return this.#used; }
  async arrayBuffer() { this.#used = true; return this.#bytes.buffer.slice(this.#bytes.byteOffset, this.#bytes.byteOffset + this.#bytes.byteLength); }
  async text() { this.#used = true; return utf8dec(this.#bytes); }
  async json() { return JSON.parse(await this.text()); }
  clone() { return new Response(this.#bytes.slice(), this); }
}
def('Headers', Headers); def('Response', Response);
I.http = async desc => {
  const r = await H.http(desc);
  return { status: r.status, statusText: r.statusText || '', headers: r.headers || [], bodyBase64: r.bodyBase64 || '', responseTime: r.responseTime || 0, url: r.url || desc.url };
};
def('fetch', async (input, init = {}) => {
  const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
  const method = String(init.method || (typeof input === 'object' && input.method) || 'GET').toUpperCase();
  const hs = new Headers(init.headers || (typeof input === 'object' ? input.headers : undefined)); const headers = []; hs.forEach((v, k) => headers.push([k, v]));
  let body = init.body; let bodyBase64 = null;
  if (body != null) { if (typeof body === 'string') bodyBase64 = b64enc(utf8enc(body)); else if (body instanceof URLSearchParams) { bodyBase64 = b64enc(utf8enc(body.toString())); if (!hs.has('content-type')) headers.push(['content-type', 'application/x-www-form-urlencoded;charset=UTF-8']); } else if (ArrayBuffer.isView(body)) bodyBase64 = b64enc(new Uint8Array(body.buffer, body.byteOffset, body.byteLength)); else if (body instanceof ArrayBuffer) bodyBase64 = b64enc(new Uint8Array(body)); else bodyBase64 = b64enc(utf8enc(String(body))); }
  const r = await I.http({ url: String(url), method, headers, bodyBase64, redirect: init.redirect || 'follow' });
  const resp = new Response(b64dec(r.bodyBase64), { status: r.status, statusText: r.statusText, headers: r.headers, url: r.url }); return resp;
});

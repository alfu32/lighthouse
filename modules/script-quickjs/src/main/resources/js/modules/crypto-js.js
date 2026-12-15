// CryptoJS-compatible subset: MD5, SHA1, SHA224?(no), SHA256, SHA384, SHA512, HMAC, enc.{Hex,Utf8,Base64,Latin1}, lib.WordArray.
// Pure JS so the API stays synchronous. AES/DES/RC4/PBKDF2 are NOT provided (use crypto.subtle).
const I = globalThis.__lhi;
const toWords = b => { const w = []; for (let i = 0; i < b.length; i++) w[i >>> 2] |= b[i] << (24 - (i % 4) * 8); return w; };
const toBytes = (w, n) => { const b = new Uint8Array(n); for (let i = 0; i < n; i++) b[i] = (w[i >>> 2] >>> (24 - (i % 4) * 8)) & 255; return b; };
class WordArray {
  constructor(words, sigBytes) { this.words = words || []; this.sigBytes = sigBytes === undefined ? this.words.length * 4 : sigBytes; }
  static create(w, n) { return new WordArray(w, n); }
  static random(n) { const b = I.randomBytes(n); return new WordArray(toWords(b), n); }
  toString(enc) { return (enc || Hex).stringify(this); }
  concat(o) { const b = new Uint8Array(this.sigBytes + o.sigBytes); b.set(this.bytes()); b.set(o.bytes(), this.sigBytes); this.words = toWords(b); this.sigBytes = b.length; return this; }
  clone() { return new WordArray(this.words.slice(), this.sigBytes); } clamp() { return this; }
  bytes() { return toBytes(this.words, this.sigBytes); }
}
const fromBytes = b => new WordArray(toWords(b), b.length);
const Hex = { stringify: wa => Array.from(wa.bytes(), x => (x < 16 ? '0' : '') + x.toString(16)).join(''), parse: s => fromBytes(Uint8Array.from((s.match(/../g) || []).map(x => parseInt(x, 16)))) };
const Utf8 = { stringify: wa => I.utf8dec(wa.bytes()), parse: s => fromBytes(I.utf8enc(s)) };
const Latin1 = { stringify: wa => Array.from(wa.bytes(), x => String.fromCharCode(x)).join(''), parse: s => fromBytes(Uint8Array.from(s, c => c.charCodeAt(0) & 255)) };
const Base64 = { stringify: wa => I.b64enc(wa.bytes()), parse: s => fromBytes(I.b64dec(s)) };
const Base64url = { stringify: wa => I.b64enc(wa.bytes(), true), parse: s => fromBytes(I.b64dec(s)) };
const asBytes = d => typeof d === 'string' ? I.utf8enc(d) : d.bytes();

const rotl = (x, n) => (x << n) | (x >>> (32 - n));
function pad(bytes, block, lenBytes, be) {
  const n = bytes.length; const total = Math.ceil((n + 1 + lenBytes) / block) * block; const o = new Uint8Array(total); o.set(bytes); o[n] = 0x80; const bits = BigInt(n) * 8n;
  for (let i = 0; i < lenBytes; i++) o[be ? total - 1 - i : total - lenBytes + i] = Number((bits >> BigInt(8 * i)) & 255n);
  return o;
}
function md5(bytes) {
  const K = new Int32Array(64), S = [7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21]; for (let i = 0; i < 64; i++) K[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 4294967296) | 0;
  const p = pad(bytes, 64, 8, false); const dv = new DataView(p.buffer); let a0 = 0x67452301, b0 = 0xefcdab89 | 0, c0 = 0x98badcfe | 0, d0 = 0x10325476;
  for (let o = 0; o < p.length; o += 64) {
    const M = []; for (let i = 0; i < 16; i++) M[i] = dv.getInt32(o + i * 4, true); let A = a0, B = b0, C = c0, D = d0;
    for (let i = 0; i < 64; i++) { let F, g; if (i < 16) { F = (B & C) | (~B & D); g = i; } else if (i < 32) { F = (D & B) | (~D & C); g = (5 * i + 1) % 16; } else if (i < 48) { F = B ^ C ^ D; g = (3 * i + 5) % 16; } else { F = C ^ (B | ~D); g = (7 * i) % 16; } F = (F + A + K[i] + M[g]) | 0; A = D; D = C; C = B; B = (B + rotl(F, S[(i >> 4) * 4 + (i % 4)])) | 0; }
    a0 = (a0 + A) | 0; b0 = (b0 + B) | 0; c0 = (c0 + C) | 0; d0 = (d0 + D) | 0;
  }
  const out = new Uint8Array(16), ov = new DataView(out.buffer); [a0, b0, c0, d0].forEach((v, i) => ov.setInt32(i * 4, v, true)); return out;
}
function sha1(bytes) {
  const p = pad(bytes, 64, 8, true); const dv = new DataView(p.buffer); let h = [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0].map(x => x | 0);
  for (let o = 0; o < p.length; o += 64) { const w = new Int32Array(80); for (let i = 0; i < 16; i++) w[i] = dv.getInt32(o + i * 4); for (let i = 16; i < 80; i++) w[i] = rotl(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1); let [a, b, c, d, e] = h;
    for (let i = 0; i < 80; i++) { let f, k; if (i < 20) { f = (b & c) | (~b & d); k = 0x5A827999; } else if (i < 40) { f = b ^ c ^ d; k = 0x6ED9EBA1; } else if (i < 60) { f = (b & c) | (b & d) | (c & d); k = 0x8F1BBCDC | 0; } else { f = b ^ c ^ d; k = 0xCA62C1D6 | 0; } const t = (rotl(a, 5) + f + e + k + w[i]) | 0; e = d; d = c; c = rotl(b, 30); b = a; a = t; }
    h = [(h[0] + a) | 0, (h[1] + b) | 0, (h[2] + c) | 0, (h[3] + d) | 0, (h[4] + e) | 0]; }
  const out = new Uint8Array(20), ov = new DataView(out.buffer); h.forEach((v, i) => ov.setInt32(i * 4, v)); return out;
}
const primes = n => { const o = []; for (let c = 2; o.length < n; c++) if (o.every(p => c % p)) o.push(c); return o; };
const iroot = (n, k) => { let x = 1n << BigInt(Math.ceil(n.toString(2).length / k) + 1); for (;;) { const y = ((BigInt(k) - 1n) * x + n / x ** (BigInt(k) - 1n)) / BigInt(k); if (y >= x) return x; x = y; } };
let K256, K512;
function sha256(bytes) {
  if (!K256) K256 = primes(64).map(p => Number(BigInt.asUintN(32, iroot(BigInt(p) << 96n, 3))) | 0);
  let h = primes(8).map(p => Number(BigInt.asUintN(32, iroot(BigInt(p) << 64n, 2))) | 0);
  const p = pad(bytes, 64, 8, true); const dv = new DataView(p.buffer); const ror = (x, n) => (x >>> n) | (x << (32 - n));
  for (let o = 0; o < p.length; o += 64) { const w = new Int32Array(64); for (let i = 0; i < 16; i++) w[i] = dv.getInt32(o + i * 4); for (let i = 16; i < 64; i++) { const s0 = ror(w[i - 15], 7) ^ ror(w[i - 15], 18) ^ (w[i - 15] >>> 3), s1 = ror(w[i - 2], 17) ^ ror(w[i - 2], 19) ^ (w[i - 2] >>> 10); w[i] = (w[i - 16] + s0 + w[i - 7] + s1) | 0; }
    let [a, b, c, d, e, f, g, hh] = h; for (let i = 0; i < 64; i++) { const S1 = ror(e, 6) ^ ror(e, 11) ^ ror(e, 25), ch = (e & f) ^ (~e & g), t1 = (hh + S1 + ch + K256[i] + w[i]) | 0, S0 = ror(a, 2) ^ ror(a, 13) ^ ror(a, 22), mj = (a & b) ^ (a & c) ^ (b & c), t2 = (S0 + mj) | 0; hh = g; g = f; f = e; e = (d + t1) | 0; d = c; c = b; b = a; a = (t1 + t2) | 0; }
    h = [h[0] + a, h[1] + b, h[2] + c, h[3] + d, h[4] + e, h[5] + f, h[6] + g, h[7] + hh].map(x => x | 0); }
  const out = new Uint8Array(32), ov = new DataView(out.buffer); h.forEach((v, i) => ov.setInt32(i * 4, v)); return out;
}
function sha512(bytes, is384) {
  if (!K512) K512 = primes(80).map(p => BigInt.asUintN(64, iroot(BigInt(p) << 192n, 3)));
  const pr = primes(16); let h = (is384 ? pr.slice(8) : pr.slice(0, 8)).map(p => BigInt.asUintN(64, iroot(BigInt(p) << 128n, 2)));
  const M = (1n << 64n) - 1n, ror = (x, n) => ((x >> BigInt(n)) | (x << BigInt(64 - n))) & M; const p = pad(bytes, 128, 16, true); const dv = new DataView(p.buffer);
  for (let o = 0; o < p.length; o += 128) { const w = []; for (let i = 0; i < 16; i++) w[i] = dv.getBigUint64(o + i * 8); for (let i = 16; i < 80; i++) { const s0 = ror(w[i - 15], 1) ^ ror(w[i - 15], 8) ^ (w[i - 15] >> 7n), s1 = ror(w[i - 2], 19) ^ ror(w[i - 2], 61) ^ (w[i - 2] >> 6n); w[i] = (w[i - 16] + s0 + w[i - 7] + s1) & M; }
    let [a, b, c, d, e, f, g, hh] = h; for (let i = 0; i < 80; i++) { const S1 = ror(e, 14) ^ ror(e, 18) ^ ror(e, 41), ch = (e & f) ^ (~e & M & g), t1 = (hh + S1 + ch + K512[i] + w[i]) & M, S0 = ror(a, 28) ^ ror(a, 34) ^ ror(a, 39), mj = (a & b) ^ (a & c) ^ (b & c), t2 = (S0 + mj) & M; hh = g; g = f; f = e; e = (d + t1) & M; d = c; c = b; b = a; a = (t1 + t2) & M; }
    h = [h[0] + a, h[1] + b, h[2] + c, h[3] + d, h[4] + e, h[5] + f, h[6] + g, h[7] + hh].map(x => x & M); }
  const out = new Uint8Array(64), ov = new DataView(out.buffer); h.forEach((v, i) => ov.setBigUint64(i * 8, v)); return is384 ? out.subarray(0, 48) : out;
}
const HASHES = { MD5: [md5, 64], SHA1: [sha1, 64], SHA256: [sha256, 64], SHA384: [b => sha512(b, true), 128], SHA512: [b => sha512(b, false), 128] };
const hmac = (fn, block, key, msg) => { if (key.length > block) key = fn(key); const k = new Uint8Array(block); k.set(key); const ip = k.map(x => x ^ 0x36), op = k.map(x => x ^ 0x5c); const inner = fn(Uint8Array.from([...ip, ...msg])); return fn(Uint8Array.from([...op, ...inner])); };
const C = { lib: { WordArray }, enc: { Hex, Utf8, Latin1, Base64, Base64url }, algo: {}, mode: {}, pad: {}, format: {} };
for (const [name, [fn, block]] of Object.entries(HASHES)) { C[name] = (d) => fromBytes(fn(asBytes(d))); C['Hmac' + name] = (d, k) => fromBytes(hmac(fn, block, asBytes(k), asBytes(d))); }
for (const n of ['AES', 'DES', 'TripleDES', 'RC4', 'Rabbit', 'PBKDF2', 'EvpKDF', 'SHA3', 'RIPEMD160', 'SHA224']) { const f = () => { throw new Error('CryptoJS.' + n + ' is not supported in Lighthouse scripts (use crypto.subtle for AES/HMAC/digest)'); }; f.encrypt = f; f.decrypt = f; C[n] = f; }
module.exports = C; module.exports.default = C;

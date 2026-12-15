// Node `crypto` subset (createHash/createHmac/randomBytes/randomUUID/randomInt/timingSafeEqual) over the bundled crypto-js.
const C = require('crypto-js'); const I = globalThis.__lhi;
const ALG = { md5: 'MD5', sha1: 'SHA1', 'sha-1': 'SHA1', sha256: 'SHA256', 'sha-256': 'SHA256', sha384: 'SHA384', 'sha-384': 'SHA384', sha512: 'SHA512', 'sha-512': 'SHA512' };
const alg = a => { const k = ALG[String(a).toLowerCase()]; if (!k) throw new Error('Digest method not supported: ' + a); return k; };
const wa = b => C.enc.Hex.parse(Buffer.from(b).toString('hex')); const out = (hex, enc) => { const b = Buffer.from(hex, 'hex'); return enc ? b.toString(enc) : b; };
const bytes = (d, enc) => typeof d === 'string' ? Buffer.from(d, enc) : Buffer.from(d);
const mk = (finish) => { const parts = []; const h = { update(d, enc) { parts.push(bytes(d, enc)); return h; }, digest(enc) { return finish(Buffer.concat(parts), enc); } }; return h; };
module.exports = {
  createHash: a => { const A = alg(a); return mk((b, enc) => out(C[A](wa(b)).toString(), enc)); },
  createHmac: (a, key) => { const A = alg(a); return mk((b, enc) => out(C['Hmac' + A](wa(b), wa(bytes(key))).toString(), enc)); },
  randomBytes: n => Buffer.from(I.randomBytes(n)), randomUUID: () => I.uuid4(), randomInt: (lo, hi) => { if (hi === undefined) { hi = lo; lo = 0; } return lo + Math.floor(Math.random() * (hi - lo)); },
  timingSafeEqual: (a, b) => { if (a.length !== b.length) throw new RangeError('Input buffers must have the same byte length'); let d = 0; for (let i = 0; i < a.length; i++) d |= a[i] ^ b[i]; return d === 0; }, getHashes: () => Object.keys(ALG), webcrypto: crypto, subtle: crypto.subtle, getRandomValues: crypto.getRandomValues,
};

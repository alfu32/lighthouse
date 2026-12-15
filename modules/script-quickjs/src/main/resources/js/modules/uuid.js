const I = globalThis.__lhi;
const hex = []; for (let i = 0; i < 256; i++) hex.push((i + 256).toString(16).slice(1));
const fmt = b => hex[b[0]] + hex[b[1]] + hex[b[2]] + hex[b[3]] + '-' + hex[b[4]] + hex[b[5]] + '-' + hex[b[6]] + hex[b[7]] + '-' + hex[b[8]] + hex[b[9]] + '-' + hex[b[10]] + hex[b[11]] + hex[b[12]] + hex[b[13]] + hex[b[14]] + hex[b[15]];
const parse = s => { if (!validate(s)) throw new TypeError('Invalid UUID'); const h = s.replace(/-/g, ''); return Uint8Array.from(h.match(/../g).map(x => parseInt(x, 16))); };
const validate = s => typeof s === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(s);
const v4 = () => I.uuid4();
const v1 = () => { const b = I.randomBytes(16); const t = BigInt(Date.now()) * 10000n + 122192928000000000n; const tl = Number(t & 0xffffffffn), tm = Number((t >> 32n) & 0xffffn), th = Number((t >> 48n) & 0x0fffn) | 0x1000; b[0] = tl >>> 24; b[1] = (tl >>> 16) & 255; b[2] = (tl >>> 8) & 255; b[3] = tl & 255; b[4] = tm >> 8; b[5] = tm & 255; b[6] = th >> 8; b[7] = th & 255; b[8] = (b[8] & 63) | 128; return fmt(b); };
module.exports = { v1, v4, validate, parse, stringify: a => fmt(a), version: s => { if (!validate(s)) throw new TypeError('Invalid UUID'); return parseInt(s[14], 16); }, NIL: '00000000-0000-0000-0000-000000000000' };
module.exports.default = module.exports;

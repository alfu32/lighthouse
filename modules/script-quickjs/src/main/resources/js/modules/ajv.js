// JSON Schema validator (draft-04..2019 subset) with an Ajv-compatible facade and tv4 shim.
const typeOk = (t, v) => t === 'integer' ? Number.isInteger(v) : t === 'number' ? typeof v === 'number' && Number.isFinite(v) : t === 'string' ? typeof v === 'string' : t === 'boolean' ? typeof v === 'boolean' : t === 'null' ? v === null : t === 'array' ? Array.isArray(v) : t === 'object' ? v !== null && typeof v === 'object' && !Array.isArray(v) : false;
const eq = (a, b) => JSON.stringify(canon(a)) === JSON.stringify(canon(b));
const canon = v => Array.isArray(v) ? v.map(canon) : v && typeof v === 'object' ? Object.fromEntries(Object.keys(v).sort().map(k => [k, canon(v[k])])) : v;
const FORMATS = {
  'date-time': s => /^\d{4}-\d{2}-\d{2}[Tt ]\d{2}:\d{2}:\d{2}(\.\d+)?([Zz]|[+-]\d{2}:\d{2})$/.test(s) && !Number.isNaN(Date.parse(s)), date: s => /^\d{4}-\d{2}-\d{2}$/.test(s) && !Number.isNaN(Date.parse(s)), time: s => /^\d{2}:\d{2}:\d{2}/.test(s),
  email: s => /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(s), uri: s => /^[a-zA-Z][a-zA-Z0-9+.\-]*:[^\s]*$/.test(s), 'uri-reference': s => !/\s/.test(s), uuid: s => /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(s),
  ipv4: s => /^(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}$/.test(s), ipv6: s => /^[0-9a-f:]+$/i.test(s) && s.includes(':'), hostname: s => /^[a-z0-9]([a-z0-9\-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9\-]{0,61}[a-z0-9])?)*$/i.test(s), regex: s => { try { new RegExp(s); return true; } catch { return false; } },
};
function deref(ref, root, defs) { if (ref === '#') return root; if (ref.startsWith('#/')) { let c = root; for (const p of ref.slice(2).split('/')) { c = c && c[decodeURIComponent(p).replace(/~1/g, '/').replace(/~0/g, '~')]; } return c; } return defs[ref] || defs[ref.replace(/#$/, '')]; }
function validate(schema, data, opts = {}) {
  const errors = []; const root = schema; const defs = opts.schemas || {};
  const err = (path, kw, message, params, sp) => errors.push({ instancePath: path, schemaPath: sp, keyword: kw, params: params || {}, message });
  function walk(s, v, path, sp) {
    if (s === true || s === undefined) return true; if (s === false) { err(path, 'false schema', 'boolean schema is false', {}, sp); return false; }
    const start = errors.length;
    if (s.$ref) { const t = deref(s.$ref, root, defs); if (!t) err(path, '$ref', `can't resolve reference ${s.$ref}`, { ref: s.$ref }, sp); else walk(t, v, path, s.$ref); }
    if (s.type !== undefined) { const ts = [].concat(s.type); if (!(ts.some(t => typeOk(t, v)) || (s.nullable === true && v === null))) err(path, 'type', `must be ${ts.join(',')}`, { type: s.type }, sp + '/type'); }
    if (s.enum && !s.enum.some(e => eq(e, v))) err(path, 'enum', 'must be equal to one of the allowed values', { allowedValues: s.enum }, sp + '/enum');
    if ('const' in s && !eq(s.const, v)) err(path, 'const', 'must be equal to constant', { allowedValue: s.const }, sp + '/const');
    if (typeof v === 'number') {
      if (s.minimum !== undefined && (s.exclusiveMinimum === true ? v <= s.minimum : v < s.minimum)) err(path, 'minimum', `must be >= ${s.minimum}`, { limit: s.minimum }, sp + '/minimum');
      if (s.maximum !== undefined && (s.exclusiveMaximum === true ? v >= s.maximum : v > s.maximum)) err(path, 'maximum', `must be <= ${s.maximum}`, { limit: s.maximum }, sp + '/maximum');
      if (typeof s.exclusiveMinimum === 'number' && v <= s.exclusiveMinimum) err(path, 'exclusiveMinimum', `must be > ${s.exclusiveMinimum}`, { limit: s.exclusiveMinimum }, sp);
      if (typeof s.exclusiveMaximum === 'number' && v >= s.exclusiveMaximum) err(path, 'exclusiveMaximum', `must be < ${s.exclusiveMaximum}`, { limit: s.exclusiveMaximum }, sp);
      if (s.multipleOf && Math.abs(v / s.multipleOf - Math.round(v / s.multipleOf)) > 1e-9) err(path, 'multipleOf', `must be multiple of ${s.multipleOf}`, { multipleOf: s.multipleOf }, sp);
    }
    if (typeof v === 'string') {
      const len = [...v].length;
      if (s.minLength !== undefined && len < s.minLength) err(path, 'minLength', `must NOT have fewer than ${s.minLength} characters`, { limit: s.minLength }, sp + '/minLength');
      if (s.maxLength !== undefined && len > s.maxLength) err(path, 'maxLength', `must NOT have more than ${s.maxLength} characters`, { limit: s.maxLength }, sp + '/maxLength');
      if (s.pattern !== undefined && !new RegExp(s.pattern).test(v)) err(path, 'pattern', `must match pattern "${s.pattern}"`, { pattern: s.pattern }, sp + '/pattern');
      if (s.format && FORMATS[s.format] && !FORMATS[s.format](v)) err(path, 'format', `must match format "${s.format}"`, { format: s.format }, sp + '/format');
    }
    if (Array.isArray(v)) {
      if (s.minItems !== undefined && v.length < s.minItems) err(path, 'minItems', `must NOT have fewer than ${s.minItems} items`, { limit: s.minItems }, sp + '/minItems');
      if (s.maxItems !== undefined && v.length > s.maxItems) err(path, 'maxItems', `must NOT have more than ${s.maxItems} items`, { limit: s.maxItems }, sp + '/maxItems');
      if (s.uniqueItems && v.some((x, i) => v.findIndex(y => eq(x, y)) !== i)) err(path, 'uniqueItems', 'must NOT have duplicate items', {}, sp + '/uniqueItems');
      if (Array.isArray(s.items)) { v.forEach((x, i) => { if (i < s.items.length) walk(s.items[i], x, `${path}/${i}`, sp + `/items/${i}`); else if (s.additionalItems === false) err(path, 'additionalItems', 'must NOT have additional items', {}, sp); else if (typeof s.additionalItems === 'object') walk(s.additionalItems, x, `${path}/${i}`, sp + '/additionalItems'); }); }
      else if (s.items !== undefined) v.forEach((x, i) => walk(s.items, x, `${path}/${i}`, sp + '/items'));
      if (s.contains !== undefined && !v.some(x => { const n = errors.length; const ok = walk(s.contains, x, path, sp); errors.length = n; return ok; })) err(path, 'contains', 'must contain at least 1 valid item', {}, sp + '/contains');
    }
    if (v !== null && typeof v === 'object' && !Array.isArray(v)) {
      const keys = Object.keys(v);
      for (const r of s.required || []) if (!(r in v)) err(path, 'required', `must have required property '${r}'`, { missingProperty: r }, sp + '/required');
      if (s.minProperties !== undefined && keys.length < s.minProperties) err(path, 'minProperties', `must NOT have fewer than ${s.minProperties} properties`, { limit: s.minProperties }, sp);
      if (s.maxProperties !== undefined && keys.length > s.maxProperties) err(path, 'maxProperties', `must NOT have more than ${s.maxProperties} properties`, { limit: s.maxProperties }, sp);
      const props = s.properties || {}, pats = Object.keys(s.patternProperties || {});
      for (const k of keys) {
        let matched = false;
        if (k in props) { matched = true; walk(props[k], v[k], `${path}/${k}`, sp + `/properties/${k}`); }
        for (const p of pats) if (new RegExp(p).test(k)) { matched = true; walk(s.patternProperties[p], v[k], `${path}/${k}`, sp + `/patternProperties/${p}`); }
        if (!matched) { if (s.additionalProperties === false) err(path, 'additionalProperties', 'must NOT have additional properties', { additionalProperty: k }, sp + '/additionalProperties'); else if (s.additionalProperties && typeof s.additionalProperties === 'object') walk(s.additionalProperties, v[k], `${path}/${k}`, sp + '/additionalProperties'); }
      }
      for (const [k, d] of Object.entries(s.dependencies || s.dependentRequired || {})) if (k in v) { if (Array.isArray(d)) for (const r of d) { if (!(r in v)) err(path, 'dependencies', `must have property ${r} when property ${k} is present`, { property: k, missingProperty: r }, sp); } else walk(d, v, path, sp); }
      if (s.propertyNames) for (const k of keys) walk(s.propertyNames, k, path, sp + '/propertyNames');
    }
    if (s.allOf) s.allOf.forEach((x, i) => walk(x, v, path, sp + `/allOf/${i}`));
    if (s.anyOf) { const before = errors.length; const ok = s.anyOf.some((x, i) => walk(x, v, path, sp + `/anyOf/${i}`)); if (ok) errors.length = before; else err(path, 'anyOf', 'must match a schema in anyOf', {}, sp + '/anyOf'); }
    if (s.oneOf) { let c = 0; s.oneOf.forEach((x, i) => { const n = errors.length; if (walk(x, v, path, sp + `/oneOf/${i}`)) c++; errors.length = n; }); if (c !== 1) err(path, 'oneOf', c === 0 ? 'must match exactly one schema in oneOf' : 'must match exactly one schema in oneOf (matches ' + c + ')', { passingSchemas: c }, sp + '/oneOf'); }
    if (s.not) { const n = errors.length; const r = walk(s.not, v, path, sp + '/not'); errors.length = n; if (r) err(path, 'not', 'must NOT be valid', {}, sp + '/not'); }
    if (s.if) { const n = errors.length; const r = walk(s.if, v, path, sp + '/if'); errors.length = n; if (r && s.then) walk(s.then, v, path, sp + '/then'); else if (!r && s.else) walk(s.else, v, path, sp + '/else'); }
    return errors.length === start;
  }
  walk(schema, data, '', '#'); return errors;
}
class Ajv {
  constructor(opts = {}) { this.opts = opts; this.schemas = {}; this.errors = null; }
  addSchema(s, key) { this.schemas[key || s.$id || s.id || ''] = s; return this; } addFormat(n, f) { FORMATS[n] = typeof f === 'function' ? f : s => f.test(s); return this; } addKeyword() { return this; }
  compile(schema) { const self = this; const fn = data => { fn.errors = validate(schema, data, { schemas: self.schemas }); self.errors = fn.errors.length ? fn.errors : null; fn.errors = self.errors; return !self.errors; }; fn.schema = schema; return fn; }
  validate(schema, data) { const s = typeof schema === 'string' ? this.schemas[schema] : schema; return this.compile(s)(data); }
  errorsText(errors = this.errors, o = {}) { if (!errors || !errors.length) return 'No errors'; const sep = o.separator || ', ', dp = o.dataVar ?? 'data'; return errors.map(e => dp + e.instancePath.replace(/\//g, '.') + ' ' + e.message).join(sep); }
}
Ajv.default = Ajv; Ajv.validate = validate; Ajv.Ajv = Ajv;
module.exports = Ajv;

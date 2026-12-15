// Small chai-compatible assertion library (expect / assert / should). Clean-room implementation of the
// documented chai BDD/TDD API; message formats follow chai's ("expected 1 to equal 2").
const I = globalThis.__lhi;

class AssertionError extends Error {
  constructor(message, props, ssf) { super(message); this.name = 'AssertionError'; if (props) Object.assign(this, props); this.showDiff = props && props.showDiff !== undefined ? props.showDiff : true; }
}
const typeOf = v => { if (v === null) return 'null'; if (v === undefined) return 'undefined'; const t = typeof v; if (t !== 'object') return t === 'function' ? 'function' : t; if (Array.isArray(v)) return 'array'; const s = Object.prototype.toString.call(v).slice(8, -1).toLowerCase(); return s; };

function inspect(v, depth = 0, seen = []) {
  const t = typeOf(v);
  if (t === 'string') return "'" + v.replace(/\\/g, '\\\\').replace(/'/g, "\\'").replace(/\n/g, '\\n') + "'";
  if (t === 'number') return Object.is(v, -0) ? '-0' : String(v);
  if (t === 'bigint') return v + 'n';
  if (t === 'function') return v.name ? `[Function: ${v.name}]` : '[Function]';
  if (t === 'symbol') return String(v);
  if (t === 'date') return isNaN(v) ? 'Invalid Date' : v.toISOString();
  if (t === 'regexp') return String(v);
  if (t === 'error') return `[${v.name}: ${v.message}]`;
  if (t === 'null' || t === 'undefined' || t === 'boolean') return String(v);
  if (seen.includes(v)) return '[Circular]';
  if (depth > 2) return Array.isArray(v) ? '[ Array ]' : '[ Object ]';
  seen = seen.concat([v]);
  if (t === 'array') { if (!v.length) return '[]'; const s = '[ ' + v.map(x => inspect(x, depth + 1, seen)).join(', ') + ' ]'; return s.length > 72 ? `[ Array(${v.length}) ]` : s; }
  if (t === 'map') { const s = 'Map{ ' + [...v].map(([k, x]) => inspect(k, depth + 1, seen) + ' => ' + inspect(x, depth + 1, seen)).join(', ') + ' }'; return v.size ? s : 'Map{}'; }
  if (t === 'set') { return v.size ? 'Set{ ' + [...v].map(x => inspect(x, depth + 1, seen)).join(', ') + ' }' : 'Set{}'; }
  const keys = Object.keys(v); if (!keys.length) return '{}';
  const s = '{ ' + keys.map(k => (/^[A-Za-z_$][\w$]*$/.test(k) ? k : inspect(k)) + ': ' + inspect(v[k], depth + 1, seen)).join(', ') + ' }';
  return s.length > 72 ? `{ Object (${keys.slice(0, 4).join(', ')}${keys.length > 4 ? ', ...' : ''}) }` : s;
}

function deepEqual(a, b, seen = []) {
  if (Object.is(a, b)) return true;
  if (typeof a !== typeof b || a === null || b === null || typeof a !== 'object') return false;
  const ta = typeOf(a), tb = typeOf(b); if (ta !== tb) return false;
  if (seen.some(([x, y]) => x === a && y === b)) return true; seen = seen.concat([[a, b]]);
  if (ta === 'date') return a.getTime() === b.getTime();
  if (ta === 'regexp') return String(a) === String(b);
  if (ta === 'error') return a.name === b.name && a.message === b.message;
  if (ta === 'array' || ArrayBuffer.isView(a)) { if (a.length !== b.length) return false; for (let i = 0; i < a.length; i++) if (!deepEqual(a[i], b[i], seen)) return false; return true; }
  if (ta === 'map') { if (a.size !== b.size) return false; for (const [k, v] of a) { if (!b.has(k) || !deepEqual(v, b.get(k), seen)) return false; } return true; }
  if (ta === 'set') { if (a.size !== b.size) return false; outer: for (const x of a) { if (b.has(x)) continue; for (const y of b) if (deepEqual(x, y, seen)) continue outer; return false; } return true; }
  const ka = Object.keys(a).sort(), kb = Object.keys(b).sort(); if (ka.length !== kb.length) return false;
  for (let i = 0; i < ka.length; i++) { if (ka[i] !== kb[i]) return false; if (!deepEqual(a[ka[i]], b[kb[i]], seen)) return false; }
  return true;
}
const getPath = (o, path) => { const parts = []; String(path).replace(/\\\./g, '\u0000').replace(/\[(\d+)\]/g, '.$1').split('.').forEach(p => parts.push(p.replace(/\u0000/g, '.'))); let cur = o; for (const p of parts) { if (cur === null || cur === undefined || !(p in Object(cur))) return { exists: false }; cur = cur[p]; } return { exists: true, value: cur }; };

class Assertion {
  constructor(obj, msg) { this.__flags = { object: obj, message: msg }; }
  __assert(ok, msg, negMsg, expected, actual, showDiff) {
    const f = this.__flags; const neg = !!f.negate; const pass = neg ? !ok : ok;
    if (pass) return;
    const t = (neg ? negMsg : msg) || '';
    const text = t.replace(/#\{this\}/g, () => inspect(f.object)).replace(/#\{exp\}/g, () => inspect(expected)).replace(/#\{act\}/g, () => inspect(actual === undefined ? f.object : actual));
    throw new AssertionError((f.message ? f.message + ': ' : '') + text, { actual: actual === undefined ? f.object : actual, expected, showDiff: showDiff !== false });
  }
}
const P = Assertion.prototype;
const prop = (names, fn) => { for (const n of [].concat(names)) Object.defineProperty(P, n, { get() { const r = fn.call(this); return r === undefined ? this : r; }, configurable: true }); };
const meth = (names, fn) => { for (const n of [].concat(names)) Object.defineProperty(P, n, { value: function (...a) { const r = fn.apply(this, a); return r === undefined ? this : r; }, configurable: true, writable: true }); };
const chainable = (names, fn, onGet) => { for (const n of [].concat(names)) Object.defineProperty(P, n, { get() { const self = this; if (onGet) onGet.call(self); const f = function (...a) { const r = fn.apply(self, a); return r === undefined ? self : r; }; Object.setPrototypeOf(f, self); return f; }, configurable: true }); };

prop(['to', 'be', 'been', 'is', 'that', 'which', 'and', 'has', 'have', 'with', 'at', 'of', 'same', 'but', 'does', 'still', 'also'], function () {});
prop('not', function () { this.__flags.negate = !this.__flags.negate; });
prop('deep', function () { this.__flags.deep = true; });
prop('nested', function () { this.__flags.nested = true; });
prop('own', function () { this.__flags.own = true; });
prop('ordered', function () { this.__flags.ordered = true; });
prop('any', function () { this.__flags.any = true; this.__flags.all = false; });
prop('all', function () { this.__flags.all = true; this.__flags.any = false; });

const eq = (self, a, b) => self.__flags.deep ? deepEqual(a, b) : a === b;
prop('ok', function () { this.__assert(!!this.__flags.object, 'expected #{this} to be truthy', 'expected #{this} to be falsy', false); });
prop('true', function () { this.__assert(this.__flags.object === true, 'expected #{this} to be true', 'expected #{this} to not be true', !this.__flags.negate); });
prop('false', function () { this.__assert(this.__flags.object === false, 'expected #{this} to be false', 'expected #{this} to not be false', !!this.__flags.negate); });
prop('null', function () { this.__assert(this.__flags.object === null, 'expected #{this} to equal null', 'expected #{this} to not equal null'); });
prop('undefined', function () { this.__assert(this.__flags.object === undefined, 'expected #{this} to equal undefined', 'expected #{this} to not equal undefined'); });
prop('NaN', function () { this.__assert(Number.isNaN(this.__flags.object), 'expected #{this} to be NaN', 'expected #{this} not to be NaN'); });
prop('exist', function () { const o = this.__flags.object; this.__assert(o !== null && o !== undefined, 'expected #{this} to exist', 'expected #{this} to not exist'); });
prop('finite', function () { this.__assert(Number.isFinite(this.__flags.object), 'expected #{this} to be a finite number', 'expected #{this} to not be a finite number'); });
prop('arguments', function () { this.__assert(typeOf(this.__flags.object) === 'arguments', 'expected #{this} to be arguments', 'expected #{this} to not be arguments'); });
prop('extensible', function () { this.__assert(Object.isExtensible(this.__flags.object), 'expected #{this} to be extensible', 'expected #{this} to not be extensible'); });
prop('sealed', function () { this.__assert(Object.isSealed(this.__flags.object), 'expected #{this} to be sealed', 'expected #{this} to not be sealed'); });
prop('frozen', function () { this.__assert(Object.isFrozen(this.__flags.object), 'expected #{this} to be frozen', 'expected #{this} to not be frozen'); });
prop('empty', function () {
  const o = this.__flags.object, t = typeOf(o); let n;
  if (t === 'array' || t === 'string') n = o.length; else if (t === 'map' || t === 'set') n = o.size; else if (t === 'object') n = Object.keys(o).length; else throw new AssertionError('.empty was passed non-string primitive ' + inspect(o));
  this.__assert(n === 0, 'expected #{this} to be empty', 'expected #{this} not to be empty');
});

meth(['equal', 'equals', 'eq'], function (v, m) { if (m) this.__flags.message = m; const o = this.__flags.object; if (this.__flags.deep) this.__assert(deepEqual(o, v), 'expected #{this} to deeply equal #{exp}', 'expected #{this} to not deeply equal #{exp}', v, o); else this.__assert(o === v, 'expected #{this} to equal #{exp}', 'expected #{this} to not equal #{exp}', v, o); });
meth(['eql', 'eqls'], function (v, m) { if (m) this.__flags.message = m; const o = this.__flags.object; this.__assert(deepEqual(o, v), 'expected #{this} to deeply equal #{exp}', 'expected #{this} to not deeply equal #{exp}', v, o); });

const lenOf = o => { const t = typeOf(o); if (t === 'map' || t === 'set') return o.size; return o.length; };
const cmp = (name, phrase, nphrase, test) => chainable(name, function (n, m) {
  if (m) this.__flags.message = m; const f = this.__flags; const o = f.object;
  if (f.doLength) { const l = lenOf(o); this.__assert(test(l, n), `expected #{this} to have a length ${phrase} #{exp} but got #{act}`, `expected #{this} to not have a length ${phrase} #{exp}`, n, l); }
  else { if (typeof o !== 'number' && typeof o !== 'bigint' && !(o instanceof Date)) throw new AssertionError('expected ' + inspect(o) + ' to be a number or a date'); this.__assert(test(o, n), `expected #{this} to be ${phrase} #{exp}`, `expected #{this} to be ${nphrase} #{exp}`, n); }
});
cmp(['above', 'gt', 'greaterThan'], 'above', 'at most', (a, b) => a > b);
cmp(['least', 'gte', 'greaterThanOrEqual'], 'at least', 'below', (a, b) => a >= b);
cmp(['below', 'lt', 'lessThan'], 'below', 'at least', (a, b) => a < b);
cmp(['most', 'lte', 'lessThanOrEqual'], 'at most', 'above', (a, b) => a <= b);
meth('within', function (lo, hi, m) { if (m) this.__flags.message = m; const f = this.__flags, o = f.object; if (f.doLength) { const l = lenOf(o); this.__assert(l >= lo && l <= hi, `expected #{this} to have a length within ${lo}..${hi}`, `expected #{this} to not have a length within ${lo}..${hi}`); } else this.__assert(o >= lo && o <= hi, `expected #{this} to be within ${lo}..${hi}`, `expected #{this} to not be within ${lo}..${hi}`, [lo, hi]); });
meth(['closeTo', 'approximately'], function (e, d, m) { if (m) this.__flags.message = m; const o = this.__flags.object; this.__assert(Math.abs(o - e) <= d, `expected #{this} to be close to ${e} +/- ${d}`, `expected #{this} not to be close to ${e} +/- ${d}`); });

chainable(['a', 'an'], function (type, m) {
  if (m) this.__flags.message = m; type = String(type).toLowerCase(); const o = this.__flags.object; const t = typeOf(o);
  this.__assert(t === type, `expected #{this} to be ${/^[aeiou]/.test(type) ? 'an' : 'a'} ${type}`, `expected #{this} not to be ${/^[aeiou]/.test(type) ? 'an' : 'a'} ${type}`);
});
const incl = function (val, m) {
  if (m) this.__flags.message = m; const f = this.__flags, o = f.object, t = typeOf(o); let ok = false;
  if (t === 'string') ok = o.includes(val);
  else if (t === 'array') ok = o.some(x => eq(this, x, val));
  else if (t === 'set') ok = f.deep ? [...o].some(x => deepEqual(x, val)) : o.has(val);
  else if (t === 'map') ok = [...o.values()].some(x => eq(this, x, val));
  else if (t === 'object' || t === 'function') {
    if (val === null || typeof val !== 'object') throw new AssertionError('the given combination of arguments (' + t + ' and ' + typeOf(val) + ') is invalid for this assertion');
    ok = Object.keys(val).every(k => k in o && eq(this, o[k], val[k]));
    return this.__assert(ok, 'expected #{this} to include #{exp}', 'expected #{this} to not include #{exp}', val);
  } else throw new AssertionError('expected ' + inspect(o) + ' to be a string, array, object, set or map');
  this.__assert(ok, 'expected #{this} to include #{exp}', 'expected #{this} to not include #{exp}', val);
};
chainable(['include', 'includes', 'contain', 'contains'], incl, function () { this.__flags.contains = true; });

chainable(['length', 'lengthOf'], function (n, m) { if (m) this.__flags.message = m; const l = lenOf(this.__flags.object); this.__flags.doLength = false; this.__assert(l === n, 'expected #{this} to have a length of #{exp} but got #{act}', 'expected #{this} to not have a length of #{act}', n, l); }, function () { this.__flags.doLength = true; });

meth('property', function (name, value, m) {
  const f = this.__flags, o = f.object;
  if (arguments.length > 1 && typeof value === 'string' && arguments.length === 3) f.message = m;
  if (o === null || o === undefined) throw new AssertionError('Target cannot be null or undefined.');
  let has, v;
  if (f.nested) { const r = getPath(o, name); has = r.exists; v = r.value; } else if (f.own) { has = Object.prototype.hasOwnProperty.call(Object(o), name); v = has ? o[name] : undefined; } else { has = (typeof o === 'object' || typeof o === 'function') ? name in o : o[name] !== undefined; v = o[name]; }
  const label = f.nested ? 'nested property' : f.own ? 'own property' : 'property';
  if (arguments.length >= 2 && !(arguments.length === 2 && false)) {
    this.__assert(has && eq(this, v, value), `expected #{this} to have ${label} ${inspect(name)} of #{exp}, but got ${inspect(v)}`, `expected #{this} to not have ${label} ${inspect(name)} of #{exp}`, value, v);
  } else this.__assert(has, `expected #{this} to have ${label} ${inspect(name)}`, `expected #{this} to not have ${label} ${inspect(name)}`);
  f.object = v;
});
meth(['ownProperty', 'haveOwnProperty'], function (name, value) { const o = this.__flags.object; const has = Object.prototype.hasOwnProperty.call(Object(o), name); if (arguments.length > 1) this.__assert(has && o[name] === value, `expected #{this} to have own property ${inspect(name)} of #{exp}`, `expected #{this} to not have own property ${inspect(name)} of #{exp}`, value); else this.__assert(has, `expected #{this} to have own property ${inspect(name)}`, `expected #{this} to not have own property ${inspect(name)}`); this.__flags.object = o[name]; });
meth(['keys', 'key'], function (...ks) {
  const f = this.__flags, o = f.object, t = typeOf(o); if (ks.length === 1 && Array.isArray(ks[0])) ks = ks[0];
  let actual = t === 'map' ? [...o.keys()] : t === 'set' ? [...o] : Object.keys(o); const exp = ks.map(String);
  actual = actual.map(String); let ok;
  if (f.any) ok = exp.some(k => actual.includes(k)); else { ok = exp.every(k => actual.includes(k)); if (!f.contains) ok = ok && actual.length === exp.length; }
  this.__assert(ok, `expected #{this} to ${f.contains ? 'contain' : 'have'} ${f.any ? 'any' : 'all'} keys ${inspect(exp)}`, `expected #{this} to not ${f.contains ? 'contain' : 'have'} ${f.any ? 'any' : 'all'} keys ${inspect(exp)}`, exp, actual);
});
meth('match', function (re, m) { if (m) this.__flags.message = m; this.__assert(re.test(this.__flags.object), 'expected #{this} to match #{exp}', 'expected #{this} not to match #{exp}', re); });
meth('string', function (s, m) { if (m) this.__flags.message = m; const o = this.__flags.object; if (typeof o !== 'string') throw new AssertionError('expected ' + inspect(o) + ' to be a string'); this.__assert(o.includes(s), 'expected #{this} to contain #{exp}', 'expected #{this} to not contain #{exp}', s); });
meth(['instanceof', 'instanceOf'], function (c, m) { if (m) this.__flags.message = m; this.__assert(this.__flags.object instanceof c, `expected #{this} to be an instance of ${c && c.name}`, `expected #{this} to not be an instance of ${c && c.name}`); });
meth('oneOf', function (list, m) { if (m) this.__flags.message = m; this.__assert(list.some(x => eq(this, x, this.__flags.object)), 'expected #{this} to be one of #{exp}', 'expected #{this} to not be one of #{exp}', list); });
meth('satisfy', function (fn, m) { if (m) this.__flags.message = m; this.__assert(!!fn(this.__flags.object), 'expected #{this} to satisfy ' + (fn.name || 'function'), 'expected #{this} to not satisfy ' + (fn.name || 'function')); });
meth('members', function (set, m) {
  if (m) this.__flags.message = m; const f = this.__flags, o = f.object; if (!Array.isArray(o)) throw new AssertionError('expected ' + inspect(o) + ' to be an array');
  const same = (a, b) => f.deep ? deepEqual(a, b) : a === b; let ok;
  if (f.ordered) ok = o.length === set.length && o.every((x, i) => same(x, set[i])); else if (f.contains) ok = set.every(x => o.some(y => same(x, y))); else ok = o.length === set.length && set.every(x => o.some(y => same(x, y))) && o.every(x => set.some(y => same(x, y)));
  this.__assert(ok, `expected #{this} to have ${f.contains ? 'the same or a superset of' : 'the same'} members as #{exp}`, `expected #{this} to not have the same members as #{exp}`, set);
});
meth(['throw', 'throws', 'Throw'], function (errLike, errMsg, m) {
  const f = this.__flags, fn = f.object; if (typeof fn !== 'function') throw new AssertionError('expected ' + inspect(fn) + ' to be a function');
  let thrown = null, did = false; try { fn(); } catch (e) { thrown = e; did = true; }
  if (errLike === undefined && errMsg === undefined) return this.__assert(did, 'expected #{this} to throw an error', 'expected #{this} to not throw an error');
  let ok = did; let desc = '';
  if (typeof errLike === 'function') { ok = ok && thrown instanceof errLike; desc = errLike.name; if (errMsg !== undefined) { ok = ok && (errMsg instanceof RegExp ? errMsg.test(thrown.message) : String(thrown && thrown.message).includes(errMsg)); desc += ' with message ' + inspect(errMsg); } }
  else if (errLike instanceof RegExp) { ok = ok && errLike.test(thrown && thrown.message); desc = 'an error matching ' + inspect(errLike); }
  else if (typeof errLike === 'string') { ok = ok && String(thrown && thrown.message).includes(errLike); desc = 'an error including ' + inspect(errLike); }
  else if (errLike instanceof Error) { ok = ok && thrown === errLike; desc = inspect(errLike); }
  this.__assert(ok, `expected #{this} to throw ${desc}` + (did ? ` but ${inspect(thrown)} was thrown` : ''), `expected #{this} to not throw ${desc}`);
});
meth(['respondTo', 'respondsTo'], function (name) { const o = this.__flags.object; const t = this.__flags.itself ? o : (o && o.prototype ? o.prototype : o); this.__assert(typeof (t && t[name]) === 'function', `expected #{this} to respond to ${inspect(name)}`, `expected #{this} to not respond to ${inspect(name)}`); });

const expect = (v, m) => new Assertion(v, m);
expect.fail = (msg) => { throw new AssertionError(msg || 'expect.fail()'); };

// ---- assert (TDD)
const assert = (ok, m) => { if (!ok) throw new AssertionError(m || 'assert.fail', { showDiff: false }); };
const A = (n, f) => { assert[n] = f; };
A('fail', m => { throw new AssertionError(m || 'assert.fail()'); });
A('isOk', (v, m) => new Assertion(v, m).ok); A('ok', assert.isOk); A('isNotOk', (v, m) => new Assertion(v, m).not.ok); A('notOk', assert.isNotOk);
A('equal', (a, b, m) => new Assertion(a, m).equal(b)); A('notEqual', (a, b, m) => new Assertion(a, m).not.equal(b));
A('strictEqual', (a, b, m) => new Assertion(a, m).equal(b)); A('notStrictEqual', (a, b, m) => new Assertion(a, m).not.equal(b));
A('deepEqual', (a, b, m) => new Assertion(a, m).eql(b)); A('deepStrictEqual', assert.deepEqual); A('notDeepEqual', (a, b, m) => new Assertion(a, m).not.eql(b));
A('isTrue', (v, m) => new Assertion(v, m).true); A('isFalse', (v, m) => new Assertion(v, m).false);
A('isNull', (v, m) => new Assertion(v, m).null); A('isNotNull', (v, m) => new Assertion(v, m).not.null);
A('isUndefined', (v, m) => new Assertion(v, m).undefined); A('isDefined', (v, m) => new Assertion(v, m).not.undefined);
A('exists', (v, m) => new Assertion(v, m).exist); A('notExists', (v, m) => new Assertion(v, m).not.exist);
A('isNaN', (v, m) => new Assertion(v, m).NaN); A('isNotNaN', (v, m) => new Assertion(v, m).not.NaN);
A('isAbove', (a, b, m) => new Assertion(a, m).above(b)); A('isBelow', (a, b, m) => new Assertion(a, m).below(b));
A('isAtLeast', (a, b, m) => new Assertion(a, m).least(b)); A('isAtMost', (a, b, m) => new Assertion(a, m).most(b));
for (const [n, t] of [['isString', 'string'], ['isNumber', 'number'], ['isBoolean', 'boolean'], ['isFunction', 'function'], ['isArray', 'array'], ['isObject', 'object']]) { A(n, (v, m) => new Assertion(v, m).a(t)); A('isNot' + n.slice(2), (v, m) => new Assertion(v, m).not.a(t)); }
A('typeOf', (v, t, m) => new Assertion(v, m).a(t)); A('notTypeOf', (v, t, m) => new Assertion(v, m).not.a(t));
A('instanceOf', (v, c, m) => new Assertion(v, m).instanceof(c)); A('notInstanceOf', (v, c, m) => new Assertion(v, m).not.instanceof(c));
A('include', (a, v, m) => new Assertion(a, m).include(v)); A('notInclude', (a, v, m) => new Assertion(a, m).not.include(v));
A('deepInclude', (a, v, m) => new Assertion(a, m).deep.include(v));
A('match', (v, re, m) => new Assertion(v, m).match(re)); A('notMatch', (v, re, m) => new Assertion(v, m).not.match(re));
A('property', (o, p, m) => new Assertion(o, m).property(p)); A('notProperty', (o, p, m) => new Assertion(o, m).not.property(p));
A('propertyVal', (o, p, v, m) => new Assertion(o, m).property(p, v)); A('lengthOf', (o, n, m) => new Assertion(o, m).lengthOf(n));
A('throws', (fn, e, msg, m) => new Assertion(fn, m).throw(e, msg)); A('doesNotThrow', (fn, m) => new Assertion(fn, m).not.throw());
A('sameMembers', (a, b, m) => new Assertion(a, m).members(b)); A('sameDeepMembers', (a, b, m) => new Assertion(a, m).deep.members(b));
A('includeMembers', (a, b, m) => new Assertion(a, m).include.members(b)); A('oneOf', (v, l, m) => new Assertion(v, m).oneOf(l));
A('closeTo', (v, e, d, m) => new Assertion(v, m).closeTo(e, d)); A('approximately', assert.closeTo);
A('isEmpty', (v, m) => new Assertion(v, m).empty); A('isNotEmpty', (v, m) => new Assertion(v, m).not.empty);
A('operator', (a, op, b, m) => { const ok = { '==': a == b, '===': a === b, '>': a > b, '>=': a >= b, '<': a < b, '<=': a <= b, '!=': a != b, '!==': a !== b }[op]; if (ok === undefined) throw new Error('Invalid operator "' + op + '"'); assert(ok, m || `expected ${inspect(a)} to be ${op} ${inspect(b)}`); });
A('keys', (o, k, m) => new Assertion(o, m).have.keys(k));

const chai = { expect, assert, Assertion, AssertionError, should() { if (!Object.prototype.hasOwnProperty.call(Object.prototype, 'should')) Object.defineProperty(Object.prototype, 'should', { get() { return new Assertion(this instanceof Number || this instanceof String || this instanceof Boolean ? this.valueOf() : this); }, set(v) { Object.defineProperty(this, 'should', { value: v, writable: true, configurable: true }); }, configurable: true }); return expect; },
  use(fn) { fn({ Assertion, AssertionError }, { addProperty: (c, n, f) => prop(n, f), addMethod: (c, n, f) => meth(n, f), flag: (o, k, v) => (v === undefined ? o.__flags[k] : (o.__flags[k] = v)), inspect }); return chai; }, util: { inspect, eql: deepEqual, type: typeOf } };
I.chai = chai; I.Assertion = Assertion; I.AssertionError = AssertionError; I.inspect = inspect; I.deepEqual = deepEqual; I.getPath = getPath; I.typeOf = typeOf;

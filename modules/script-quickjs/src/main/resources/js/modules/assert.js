const { assert: a } = require('chai');
const assert = (v, m) => a.isOk(v, m); Object.assign(assert, a);
assert.strict = assert; assert.ok = a.isOk; assert.strictEqual = a.strictEqual; assert.deepEqual = a.deepEqual; assert.deepStrictEqual = a.deepEqual; assert.notStrictEqual = a.notStrictEqual;
assert.throws = (fn, e, m) => a.throws(fn, e, m); assert.rejects = async (p, e) => { try { await (typeof p === 'function' ? p() : p); } catch (x) { return; } a.fail('Missing expected rejection'); };
module.exports = assert;

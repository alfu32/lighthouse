const Ajv = require('ajv');
const mk = (errs) => errs.map(e => ({ message: e.message, dataPath: e.instancePath, schemaPath: e.schemaPath, code: 0, params: e.params }));
const tv4 = {
  error: null, errors: [], missing: [],
  validate(data, schema) { const e = Ajv.validate(schema, data); this.errors = mk(e); this.error = this.errors[0] || null; return e.length === 0; },
  validateResult(data, schema) { const ok = this.validate(data, schema); return { valid: ok, error: this.error, missing: [] }; },
  validateMultiple(data, schema) { const ok = this.validate(data, schema); return { valid: ok, errors: this.errors, missing: [] }; },
  addSchema() {}, getSchema() {}, reset() {},
};
module.exports = tv4;

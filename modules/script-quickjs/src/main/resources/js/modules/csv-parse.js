// csv-parse/sync compatible subset: parse(input, options) -> array of records.
function parse(input, o = {}) {
  input = String(input).replace(/^﻿/, ''); const delim = o.delimiter || ',', quote = o.quote === undefined ? '"' : o.quote, esc = o.escape || quote, comment = o.comment;
  const rows = []; let row = [], f = '', inQ = false, i = 0, wasQuoted = false;
  const endField = () => { row.push(o.trim || o.ltrim || o.rtrim ? (wasQuoted ? f : (o.rtrim && !o.ltrim && !o.trim ? f.replace(/\s+$/, '') : o.ltrim && !o.trim ? f.replace(/^\s+/, '') : f.trim())) : f); f = ''; wasQuoted = false; };
  const endRow = () => { endField(); if (!(o.skip_empty_lines && row.length === 1 && row[0] === '')) rows.push(row); row = []; };
  while (i < input.length) {
    const c = input[i];
    if (inQ) { if (quote && c === esc && input[i + 1] === quote) { f += quote; i += 2; continue; } if (c === quote) { inQ = false; i++; continue; } f += c; i++; continue; }
    if (quote && c === quote && f === '') { inQ = true; wasQuoted = true; i++; continue; }
    if (comment && c === comment && f === '' && row.length === 0) { while (i < input.length && input[i] !== '\n') i++; i++; continue; }
    if (input.startsWith(delim, i)) { endField(); i += delim.length; continue; }
    if (c === '\r' && input[i + 1] === '\n') { endRow(); i += 2; continue; } if (c === '\n' || c === '\r') { endRow(); i++; continue; }
    f += c; i++;
  }
  if (inQ) throw new Error('Quote Not Closed: the parsing is finished with an opening quote'); if (f !== '' || row.length) endRow();
  let out = rows; if (o.from_line) out = out.slice(o.from_line - 1); if (o.from) out = out.slice(o.from - 1);
  let cols = o.columns;
  if (cols === true) cols = out.shift(); else if (typeof cols === 'function') cols = cols(out.shift());
  const cast = v => { if (!o.cast) return v; if (typeof o.cast === 'function') return o.cast(v, {}); if (v !== '' && !Number.isNaN(Number(v))) return Number(v); return v; };
  if (cols) { cols = cols.map(c => (typeof c === 'object' && c !== null ? c.name : c)); out = out.map((r, n) => { if (r.length !== cols.length && !o.relax_column_count) throw new Error(`Invalid Record Length: columns length is ${cols.length}, got ${r.length} on line ${n + 2}`); const rec = {}; cols.forEach((c, j) => { if (c !== undefined && c !== false && c !== null) rec[c] = cast(r[j]); }); return rec; }); }
  else out = out.map(r => r.map(cast));
  if (o.to) out = out.slice(0, o.to); return out;
}
module.exports = { parse, default: parse };

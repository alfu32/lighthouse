// xml2js-compatible subset: parseString / parseStringPromise / Parser / Builder, plus Postman's xml2Json helper.
const decode = s => s.replace(/&(#x[0-9a-fA-F]+|#\d+|lt|gt|amp|quot|apos);/g, (m, e) => ({ lt: '<', gt: '>', amp: '&', quot: '"', apos: "'" }[e] || (e[1] === 'x' ? String.fromCodePoint(parseInt(e.slice(2), 16)) : String.fromCodePoint(+e.slice(1)))));
const defaults = { attrkey: '$', charkey: '_', explicitArray: true, ignoreAttrs: false, mergeAttrs: false, explicitRoot: true, trim: false, normalize: false, normalizeTags: false, explicitChildren: false, emptyTag: '', valueProcessors: [], attrValueProcessors: [], tagNameProcessors: [], attrNameProcessors: [] };
function parse(xml, o) {
  o = Object.assign({}, defaults, o); xml = String(xml).replace(/^﻿/, '');
  const re = /<!--[\s\S]*?-->|<\?[\s\S]*?\?>|<!DOCTYPE[^>]*(?:\[[\s\S]*?\])?>|<!\[CDATA\[([\s\S]*?)\]\]>|<\/\s*([^\s>]+)\s*>|<([^\s\/>!?]+)((?:\s+[^\s=\/>]+(?:\s*=\s*(?:"[^"]*"|'[^']*'))?)*)\s*(\/?)>|([^<]+)/g;
  const root = { name: '#root', node: {}, text: '', hasChild: false }; const stack = [root]; let m;
  const proc = (v, ps) => ps.reduce((a, f) => f(a), v);
  while ((m = re.exec(xml))) {
    const top = stack[stack.length - 1];
    if (m[1] !== undefined) { top.text += m[1]; continue; }
    if (m[2] !== undefined) { const el = stack.pop(); if (!el || stack.length === 0) throw new Error('Unexpected close tag'); if (el.name !== m[2]) throw new Error(`Unexpected close tag: expected </${el.name}> but found </${m[2]}>`); finish(el, stack[stack.length - 1], o); continue; }
    if (m[3] !== undefined) {
      let name = proc(o.normalizeTags ? m[3].toLowerCase() : m[3], o.tagNameProcessors); const attrs = {}; const ar = /([^\s=]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g; let a; let any = false;
      while ((a = ar.exec(m[4] || ''))) { attrs[proc(a[1], o.attrNameProcessors)] = proc(decode(a[2] !== undefined ? a[2] : a[3]), o.attrValueProcessors); any = true; }
      const el = { name, node: {}, text: '', attrs, hasAttrs: any, hasChild: false }; top.hasChild = true;
      if (m[5] === '/') finish(el, top, o); else stack.push(el); continue;
    }
    if (m[6] !== undefined) top.text += decode(m[6]);
  }
  if (stack.length !== 1) throw new Error('Unclosed root tag');
  const r = root.node; const keys = Object.keys(r);
  if (!keys.length) return null;
  if (o.explicitRoot) { const k = keys[0]; return { [k]: o.explicitArray ? r[k][0] : r[k] }; }
  const k = keys[0]; return o.explicitArray ? r[k][0] : r[k];
}
function finish(el, parent, o) {
  let text = el.text; if (o.trim) text = text.trim(); if (o.normalize) text = text.replace(/\s+/g, ' ').trim();
  const children = el.node; const hasKids = Object.keys(children).length > 0; let val;
  text = [].concat(o.valueProcessors).reduce((a, f) => f(a, el.name), text);
  if (!hasKids && !(el.hasAttrs && !o.ignoreAttrs)) val = text === '' ? o.emptyTag : text;
  else { val = {}; if (el.hasAttrs && !o.ignoreAttrs) { if (o.mergeAttrs) for (const k of Object.keys(el.attrs)) val[k] = o.explicitArray ? [el.attrs[k]] : el.attrs[k]; else val[o.attrkey] = el.attrs; } Object.assign(val, children); if (text.trim() !== '' || (text !== '' && !hasKids && !o.trim)) val[o.charkey] = text; }
  const c = parent.node; if (o.explicitArray || c[el.name] !== undefined) { if (!Array.isArray(c[el.name])) c[el.name] = c[el.name] === undefined ? [] : [c[el.name]]; c[el.name].push(val); } else c[el.name] = val;
  if (!o.explicitArray && Array.isArray(c[el.name]) && c[el.name].length === 1 && false) c[el.name] = c[el.name][0];
}
class Parser { constructor(o) { this.options = o; } parseString(xml, cb) { let r, e = null; try { r = parse(xml, this.options); } catch (x) { e = x; } if (cb) cb(e, r); else if (e) throw e; return r; } parseStringPromise(xml) { return new Promise((res, rej) => { try { res(parse(xml, this.options)); } catch (e) { rej(e); } }); } }
const esc = s => String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
class Builder {
  constructor(o) { this.o = Object.assign({ rootName: 'root', headless: false, renderOpts: { pretty: true, indent: '  ' }, attrkey: '$', charkey: '_' }, o); }
  buildObject(obj) { const o = this.o; const keys = Object.keys(obj); const root = keys.length === 1 ? keys[0] : o.rootName; const body = keys.length === 1 ? obj[root] : obj; const out = []; this.node(root, body, 0, out); return (o.headless ? '' : '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n') + out.join(o.renderOpts.pretty ? '\n' : ''); }
  node(name, v, d, out) { const o = this.o, ind = o.renderOpts.pretty ? o.renderOpts.indent.repeat(d) : ''; if (Array.isArray(v)) { v.forEach(x => this.node(name, x, d, out)); return; }
    if (v === null || typeof v !== 'object') { out.push(`${ind}<${name}>${esc(v ?? '')}</${name}>`); return; }
    const attrs = v[o.attrkey] || {}; const a = Object.keys(attrs).map(k => ` ${k}="${esc(attrs[k]).replace(/"/g, '&quot;')}"`).join(''); const kids = Object.keys(v).filter(k => k !== o.attrkey && k !== o.charkey);
    if (!kids.length) { const t = v[o.charkey]; out.push(t === undefined ? `${ind}<${name}${a}/>` : `${ind}<${name}${a}>${esc(t)}</${name}>`); return; }
    out.push(`${ind}<${name}${a}>`); if (v[o.charkey] !== undefined) out.push(ind + o.renderOpts.indent + esc(v[o.charkey])); kids.forEach(k => this.node(k, v[k], d + 1, out)); out.push(`${ind}</${name}>`); }
}
module.exports = { parseString: (x, o, cb) => { if (typeof o === 'function') { cb = o; o = undefined; } return new Parser(o).parseString(x, cb); }, parseStringPromise: (x, o) => new Parser(o).parseStringPromise(x), Parser, Builder, defaults };

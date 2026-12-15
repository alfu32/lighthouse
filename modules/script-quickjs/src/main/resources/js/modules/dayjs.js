// Minimal dayjs/moment-compatible date library (format, add/subtract, startOf/endOf, diff, comparisons, utc).
const MONTHS = ['January', 'February', 'March', 'April', 'May', 'June', 'July', 'August', 'September', 'October', 'November', 'December'];
const DAYS = ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'];
const p2 = n => String(n).padStart(2, '0'), p3 = n => String(n).padStart(3, '0');
const UNITS = { y: 'year', year: 'year', month: 'month', minute: 'minute', min: 'minute', d: 'day', day: 'day', date: 'day', w: 'week', week: 'week', h: 'hour', hour: 'hour', s: 'second', second: 'second', ms: 'ms', millisecond: 'ms', q: 'quarter', quarter: 'quarter', m: 'minute' };
const unitOf = u => { u = String(u || 'ms'); if (u === 'M') return 'month'; const l = u.toLowerCase(); if (l === 'ms') return 'ms'; return UNITS[l] || UNITS[l.replace(/s$/, '')] || l; };
class Dayjs {
  constructor(d, utc) { this.$d = d; this.$u = !!utc; }
  get $y() { return this.$u ? this.$d.getUTCFullYear() : this.$d.getFullYear(); } get $M() { return this.$u ? this.$d.getUTCMonth() : this.$d.getMonth(); } get $D() { return this.$u ? this.$d.getUTCDate() : this.$d.getDate(); }
  get $W() { return this.$u ? this.$d.getUTCDay() : this.$d.getDay(); } get $H() { return this.$u ? this.$d.getUTCHours() : this.$d.getHours(); } get $m() { return this.$u ? this.$d.getUTCMinutes() : this.$d.getMinutes(); }
  get $s() { return this.$u ? this.$d.getUTCSeconds() : this.$d.getSeconds(); } get $ms() { return this.$u ? this.$d.getUTCMilliseconds() : this.$d.getMilliseconds(); }
  isValid() { return !Number.isNaN(this.$d.getTime()); } clone() { return new Dayjs(new Date(this.$d.getTime()), this.$u); }
  year(v) { return v === undefined ? this.$y : this.$set('year', v); } month(v) { return v === undefined ? this.$M : this.$set('month', v); } date(v) { return v === undefined ? this.$D : this.$set('day', v); } day() { return this.$W; }
  hour(v) { return v === undefined ? this.$H : this.$set('hour', v); } minute(v) { return v === undefined ? this.$m : this.$set('minute', v); } second(v) { return v === undefined ? this.$s : this.$set('second', v); } millisecond(v) { return v === undefined ? this.$ms : this.$set('ms', v); }
  $set(u, v) { const d = new Date(this.$d.getTime()); const U = this.$u ? 'UTC' : ''; const m = { year: 'FullYear', month: 'Month', day: 'Date', hour: 'Hours', minute: 'Minutes', second: 'Seconds', ms: 'Milliseconds' }[u]; d['set' + U + m](v); return new Dayjs(d, this.$u); }
  set(u, v) { return this.$set(unitOf(u), v); }
  utc() { return new Dayjs(this.$d, true); } local() { return new Dayjs(this.$d, false); }
  add(n, u) {
    if (typeof n === 'object') { let r = this; for (const k of Object.keys(n)) r = r.add(n[k], k); return r; }
    u = unitOf(u); const d = new Date(this.$d.getTime());
    if (u === 'year' || u === 'month' || u === 'quarter') { const months = u === 'year' ? n * 12 : u === 'quarter' ? n * 3 : n; const U = this.$u ? 'UTC' : ''; const day = d['get' + U + 'Date'](); d['set' + U + 'Date'](1); d['set' + U + 'Month'](d['get' + U + 'Month']() + months); const last = new Date(d['get' + U + 'FullYear'](), d['get' + U + 'Month']() + 1, 0).getDate(); d['set' + U + 'Date'](Math.min(day, last)); return new Dayjs(d, this.$u); }
    const ms = { week: 6048e5, day: 864e5, hour: 36e5, minute: 6e4, second: 1e3, ms: 1 }[u]; if (!ms) throw new Error('Unsupported unit: ' + u); d.setTime(d.getTime() + n * ms); return new Dayjs(d, this.$u);
  }
  subtract(n, u) { if (typeof n === 'object') { let r = this; for (const k of Object.keys(n)) r = r.subtract(n[k], k); return r; } return this.add(-n, u); }
  startOf(u, end) {
    u = unitOf(u); let r = this.clone(); const s = (y, M = 0, D = 1, H = 0, m = 0, sec = 0, ms = 0) => new Dayjs(this.$u ? new Date(Date.UTC(y, M, D, H, m, sec, ms)) : new Date(y, M, D, H, m, sec, ms), this.$u);
    const a = [this.$y, this.$M, this.$D, this.$H, this.$m, this.$s]; const idx = { year: 1, month: 2, day: 3, hour: 4, minute: 5, second: 6 }[u];
    if (u === 'week') { r = s(this.$y, this.$M, this.$D - this.$W); return end ? r.add(7, 'day').add(-1, 'ms') : r; }
    if (u === 'quarter') { r = s(this.$y, Math.floor(this.$M / 3) * 3); return end ? r.add(3, 'month').add(-1, 'ms') : r; }
    if (!idx) return r; const parts = a.slice(0, idx); while (parts.length < 6) parts.push(parts.length === 1 || parts.length === 2 ? (parts.length === 2 ? 1 : 0) : 0); r = s(...parts); return end ? r.add(1, u).add(-1, 'ms') : r;
  }
  endOf(u) { return this.startOf(u, true); }
  valueOf() { return this.$d.getTime(); } unix() { return Math.floor(this.$d.getTime() / 1000); } toDate() { return new Date(this.$d.getTime()); } toISOString() { return this.$d.toISOString(); } toJSON() { return this.isValid() ? this.toISOString() : null; } toString() { return this.$d.toUTCString(); }
  isBefore(o, u) { return this.endOf(u || 'ms').valueOf() < dayjs(o).valueOf(); } isAfter(o, u) { return this.startOf(u || 'ms').valueOf() > dayjs(o).valueOf(); } isSame(o, u) { const x = dayjs(o); return this.startOf(u || 'ms').valueOf() <= x.valueOf() && x.valueOf() <= this.endOf(u || 'ms').valueOf(); }
  isSameOrBefore(o, u) { return this.isSame(o, u) || this.isBefore(o, u); } isSameOrAfter(o, u) { return this.isSame(o, u) || this.isAfter(o, u); }
  isBetween(a, b) { const v = this.valueOf(); return v > dayjs(a).valueOf() && v < dayjs(b).valueOf(); }
  diff(o, u, float) {
    const x = dayjs(o); u = unitOf(u || 'ms'); const ms = this.valueOf() - x.valueOf(); let r;
    const monthDiff = (a, b) => { if (a.$D < b.$D) return -monthDiff(b, a); const whole = (b.$y - a.$y) * 12 + (b.$M - a.$M); const anchor = a.add(whole, 'month'); const c = b.valueOf() - anchor.valueOf() < 0; const anchor2 = a.add(whole + (c ? -1 : 1), 'month'); return +(-(whole + (b.valueOf() - anchor.valueOf()) / (c ? anchor.valueOf() - anchor2.valueOf() : anchor2.valueOf() - anchor.valueOf())) || 0); };
    if (u === 'month' || u === 'year' || u === 'quarter') { const m = monthDiff(this, x); r = u === 'year' ? m / 12 : u === 'quarter' ? m / 3 : m; }
    else r = ms / ({ week: 6048e5, day: 864e5, hour: 36e5, minute: 6e4, second: 1e3, ms: 1 }[u] || 1);
    return float ? r : Math.trunc(r);
  }
  daysInMonth() { return new Date(this.$y, this.$M + 1, 0).getDate(); }
  utcOffset() { return this.$u ? 0 : -this.$d.getTimezoneOffset(); }
  format(f) {
    f = f || 'YYYY-MM-DDTHH:mm:ssZ'; const off = this.utcOffset(), sign = off >= 0 ? '+' : '-', oh = p2(Math.floor(Math.abs(off) / 60)), om = p2(Math.abs(off) % 60), H = this.$H;
    const map = { YYYY: this.$y, YY: String(this.$y).slice(-2), MMMM: MONTHS[this.$M], MMM: MONTHS[this.$M].slice(0, 3), MM: p2(this.$M + 1), M: this.$M + 1, DD: p2(this.$D), D: this.$D, dddd: DAYS[this.$W], ddd: DAYS[this.$W].slice(0, 3), dd: DAYS[this.$W].slice(0, 2), d: this.$W, HH: p2(H), H, hh: p2(H % 12 || 12), h: H % 12 || 12, mm: p2(this.$m), m: this.$m, ss: p2(this.$s), s: this.$s, SSS: p3(this.$ms), A: H < 12 ? 'AM' : 'PM', a: H < 12 ? 'am' : 'pm', ZZ: sign + oh + om, Z: sign + oh + ':' + om, X: this.unix(), x: this.valueOf() };
    return f.replace(/\[([^\]]*)\]|YYYY|YY|MMMM|MMM|MM|M|DD|D|dddd|ddd|dd|d|HH|H|hh|h|mm|m|ss|s|SSS|A|a|ZZ|Z|X|x/g, (m, esc) => esc !== undefined ? esc : String(map[m]));
  }
}
const FMT_TOK = { YYYY: '(\\d{4})', YY: '(\\d{2})', MMMM: '([A-Za-z]+)', MMM: '([A-Za-z]{3})', MM: '(\\d{2})', M: '(\\d{1,2})', DD: '(\\d{2})', D: '(\\d{1,2})', HH: '(\\d{2})', H: '(\\d{1,2})', hh: '(\\d{2})', h: '(\\d{1,2})', mm: '(\\d{2})', m: '(\\d{1,2})', ss: '(\\d{2})', s: '(\\d{1,2})', SSS: '(\\d{3})', A: '([AaPp][Mm])', a: '([AaPp][Mm])' };
function parseFmt(s, f, utc) {
  const names = []; const re = new RegExp('^' + f.replace(/[.*+?^${}()|\\]/g, '\\$&').replace(/YYYY|YY|MMMM|MMM|MM|M|DD|D|HH|H|hh|h|mm|m|ss|s|SSS|A|a/g, t => { names.push(t); return FMT_TOK[t]; }) + '$');
  const m = re.exec(String(s)); if (!m) return new Date(NaN); const v = { y: 1970, M: 0, D: 1, H: 0, m: 0, s: 0, ms: 0 }; let pm = null;
  names.forEach((t, i) => { const x = m[i + 1]; if (t === 'YYYY') v.y = +x; else if (t === 'YY') v.y = 2000 + +x; else if (t === 'MM' || t === 'M') v.M = +x - 1; else if (t === 'MMMM') v.M = MONTHS.findIndex(n => n.toLowerCase() === x.toLowerCase()); else if (t === 'MMM') v.M = MONTHS.findIndex(n => n.slice(0, 3).toLowerCase() === x.toLowerCase()); else if (t === 'DD' || t === 'D') v.D = +x; else if (t === 'HH' || t === 'H' || t === 'hh' || t === 'h') v.H = +x; else if (t === 'mm' || t === 'm') v.m = +x; else if (t === 'ss' || t === 's') v.s = +x; else if (t === 'SSS') v.ms = +x; else if (t === 'A' || t === 'a') pm = x.toLowerCase() === 'pm'; });
  if (pm !== null) { if (pm && v.H < 12) v.H += 12; if (!pm && v.H === 12) v.H = 0; }
  return utc ? new Date(Date.UTC(v.y, v.M, v.D, v.H, v.m, v.s, v.ms)) : new Date(v.y, v.M, v.D, v.H, v.m, v.s, v.ms);
}
function dayjs(input, fmt, utc) {
  if (input instanceof Dayjs) return input.clone();
  let d;
  if (input === undefined || input === null && false) d = new Date(); else if (input === null) d = new Date(NaN);
  else if (input instanceof Date) d = new Date(input.getTime()); else if (typeof input === 'number') d = new Date(input);
  else if (typeof input === 'string' && typeof fmt === 'string') d = parseFmt(input, fmt, utc);
  else if (typeof input === 'string') { const m = /^(\d{4})-?(\d{2})-?(\d{2})(?:[T\s](\d{2}):?(\d{2})(?::?(\d{2})(?:[.,](\d{1,3}))?)?)?\s*(Z|[+-]\d{2}:?\d{2})?$/.exec(input.trim()); if (m && !m[8] && !utc) d = new Date(+m[1], +m[2] - 1, +m[3], +(m[4] || 0), +(m[5] || 0), +(m[6] || 0), +((m[7] || '0').padEnd(3, '0'))); else if (m && !m[8] && utc) d = new Date(Date.UTC(+m[1], +m[2] - 1, +m[3], +(m[4] || 0), +(m[5] || 0), +(m[6] || 0), +((m[7] || '0').padEnd(3, '0')))); else d = new Date(input); }
  else if (Array.isArray(input)) d = utc ? new Date(Date.UTC(...input)) : new Date(...input); else if (typeof input === 'object') d = new Date(input.year ?? 1970, input.month ?? 0, input.day ?? input.date ?? 1, input.hour ?? 0, input.minute ?? 0, input.second ?? 0, input.millisecond ?? 0); else d = new Date(input);
  return new Dayjs(d, utc);
}
dayjs.utc = (i, f) => dayjs(i, f, true); dayjs.unix = s => dayjs(s * 1000); dayjs.isDayjs = dayjs.isMoment = o => o instanceof Dayjs; dayjs.extend = () => dayjs; dayjs.locale = () => 'en';
dayjs.duration = (n, u) => { let ms = typeof n === 'object' ? Object.entries(n).reduce((a, [k, v]) => a + v * ({ year: 31536e6, month: 2592e6, week: 6048e5, day: 864e5, hour: 36e5, minute: 6e4, second: 1e3, ms: 1 }[unitOf(k)] || 0), 0) : n * ({ week: 6048e5, day: 864e5, hour: 36e5, minute: 6e4, second: 1e3, ms: 1 }[unitOf(u || 'ms')] || 1); return { asMilliseconds: () => ms, asSeconds: () => ms / 1e3, asMinutes: () => ms / 6e4, asHours: () => ms / 36e5, asDays: () => ms / 864e5, milliseconds: () => ms % 1e3, seconds: () => Math.floor(ms / 1e3) % 60, minutes: () => Math.floor(ms / 6e4) % 60, hours: () => Math.floor(ms / 36e5) % 24, days: () => Math.floor(ms / 864e5), toISOString: () => 'PT' + ms / 1e3 + 'S' }; };
module.exports = dayjs; module.exports.default = dayjs;

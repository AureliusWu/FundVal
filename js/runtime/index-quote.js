import { nullableNumber, parseQuoteTimestamp, normalizeQuoteDate } from './quote-contract.js';
import { chinaDateKey } from './market-clock.js';

export function indexQuoteStatus(observedAt, now = Date.now()) {
  const timestamp = parseQuoteTimestamp(observedAt);
  return timestamp != null && timestamp <= now && now - timestamp <= 10 * 60_000 ? 'current' : 'stale';
}

export function normalizeGoldQuote(data, now = Date.now()) {
  const latest = nullableNumber(data?.f43, { minimum: Number.MIN_VALUE });
  const previous = nullableNumber(data?.f60, { minimum: Number.MIN_VALUE });
  const price = latest ?? previous;
  if (price == null) return null;
  const seconds = nullableNumber(data?.f124, { minimum: 1, maximum: 8.64e12 });
  const observedAt = latest != null && seconds != null ? new Date(seconds * 1000).toISOString() : null;
  // f57 is an instrument code, never a closing price. A previous-close fallback
  // has neither a current timestamp nor a meaningful current-session return.
  const changePct = latest == null ? null : nullableNumber(data?.f170)
    ?? (previous == null ? null : (latest - previous) / previous * 100);
  return { name: '黄金9999', price, changePct, observedAt,
    status: latest == null ? 'stale' : indexQuoteStatus(observedAt, now), cached: false };
}

// A daily bar is dated market data, not a timestamped tick or an official
// settlement. The current day's candle may still change during trading.
export function recentGoldDate(date, now = Date.now()) {
  return typeof date === 'string' && normalizeQuoteDate(date) === date
    && date <= chinaDateKey(now) && date >= chinaDateKey(now - 7 * 86400000);
}

export function normalizeGoldDaily(data, now = Date.now()) {
  if (data?.market !== 118 || data.code !== 'AU9999' || !Array.isArray(data.klines)
    || !data.klines.length || data.klines.length > 2) return null;
  let result = null;
  for (const line of data.klines) {
    if (typeof line !== 'string' || line.length > 256) return null;
    const cols = line.split(',');
    const date = cols[0];
    if (cols.length !== 11 || !recentGoldDate(date, now)) continue;
    const price = nullableNumber(cols[2], { minimum: Number.MIN_VALUE });
    if (price == null || (result && result.dailyDate >= date)) continue;
    result = { name: '黄金9999', price, changePct: nullableNumber(cols[8]),
      dailyDate: date, observedAt: null, status: 'stale', cached: false };
  }
  return result;
}

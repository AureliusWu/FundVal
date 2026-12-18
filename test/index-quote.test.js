import test from 'node:test';
import assert from 'node:assert/strict';
import { indexQuoteStatus, normalizeGoldQuote, normalizeGoldDaily } from '../js/runtime/index-quote.js';
const now = Date.parse('2026-09-22T06:00:00Z');
test('gold never treats the security code as price or previous close as current', () => {
  assert.equal(normalizeGoldQuote({ f57: '9999', f43: null, f60: null }, now), null);
  const fallback = normalizeGoldQuote({ f43: '-', f57: '9999', f60: 800, f170: 3, f124: now / 1000 }, now);
  assert.equal(fallback.price, 800);
  assert.equal(fallback.changePct, null);
  assert.equal(fallback.observedAt, null);
  assert.equal(fallback.status, 'stale');
});
test('gold keeps genuine zero return and checks source rather than fetch time', () => {
  const current = normalizeGoldQuote({ f43: 800, f60: 800, f170: 0, f124: now / 1000 }, now);
  assert.equal(current.changePct, 0);
  assert.equal(current.status, 'current');
  assert.equal(normalizeGoldQuote({ f43: 800 }, now).status, 'stale');
  for (const time of [null, '2026-09-22', '2026-09-21 15:00:00', '2026-09-22 14:00:01']) {
    assert.equal(indexQuoteStatus(time, now), 'stale');
  }
  assert.equal(indexQuoteStatus('2026-09-22 14:00:00', now), 'current');
});

const row = (date = '2026-09-22', price = '801.25', pct = '-0.58') =>
  [date, '802', price, '803', '800', '100', '80000', '0.3', pct, '-4.65', '0'].join(',');
const bars = (klines, extra) => ({ code: 'AU9999', market: 118, klines, ...extra });
test('gold daily selects newest eligible local trading date without claiming a tick or inventing a return', () => {
  const quote = normalizeGoldDaily(bars([row('2026-09-21'), row()]), now);
  assert.deepEqual(quote, { name: '黄金9999', price: 801.25, changePct: -0.58,
    dailyDate: '2026-09-22', observedAt: null, cached: false, status: 'stale' });
  assert.equal(normalizeGoldDaily(bars([row(undefined, '801', '-')]), now).changePct, null);
  assert.equal(normalizeGoldDaily(bars([row(undefined, '801', '0')]), now).changePct, 0);
  assert.equal(normalizeGoldDaily(bars([row('2026-09-22'), row('2026-09-23')]), now).dailyDate, '2026-09-22');
});
test('gold daily rejects wrong instrument and market, implausible dates, empty bars and nonpositive prices', () => {
  for (const x of [bars([row()], { code: 'iAu999' }), bars([row()], { market: 113 }),
    bars([row('2026-09-31')]), bars([row('2026-09-01')]), bars([row('2026-09-23')]),
    bars([row(undefined, '0')]), bars([row(undefined, '-')]), bars([]), bars(['2026-09-22,800']), {}]) {
    assert.equal(normalizeGoldDaily(x, now), null);
  }
});

test('even a successful correct-contract live response without a source timestamp must use a dated bar', async () => {
  const { fetchGoldFromEastmoney } = await import('../js/runtime/gold-provider.js');
  const signal = new AbortController().signal;
  const today = new Date(Date.now() + 8 * 3600000).toISOString().slice(0, 10);
  const urls = [];
  const quote = await fetchGoldFromEastmoney(signal, operation => operation(signal), async url => {
    const u = new URL(url); urls.push(u);
    return Response.json({ rc: 0, data: u.hostname === 'push2.eastmoney.com'
      ? { f43: 812.34, f57: 'AU9999', f107: 118, f60: 811, f124: 0, f170: 0.17 }
      : bars([row(today)]) });
  });
  assert.deepEqual(urls.map(u => u.searchParams.get('secid')), ['118.AU9999', '118.AU9999']);
  assert.deepEqual([quote.price, quote.market, quote.dailyDate, quote.observedAt, quote.status],
    [801.25, 118, today, null, 'stale']);
});

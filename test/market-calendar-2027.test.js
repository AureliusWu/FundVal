import test from 'node:test';
import assert from 'node:assert/strict';
import { chinaDateKey, isSingleMarketSession, marketClock, marketRefreshDelay } from '../js/runtime/market-clock.js';

function check(market, time, marketState, dateKey, isTradingDay) {
  const clock = marketClock(market, new Date(time));
  assert.deepEqual(
    [clock.marketState, clock.dateKey, clock.isTradingDay, clock.calendarStatus],
    [marketState, dateKey, isTradingDay, isTradingDay === null ? 'unverified' : 'valid'],
    `${market} at ${time}`,
  );
  return clock;
}

test('the built-in US calendar keeps exchange-local year and previous-China-day boundaries', () => {
  const newYearChina = '2027-01-01T00:00:00+08:00';
  assert.equal(chinaDateKey(Date.parse(newYearChina)), '2027-01-01');
  check('us', newYearChina, 'open', '2026-12-31', true);
  check('us', '2027-01-01T04:59:59+08:00', 'open', '2026-12-31', true);
  check('us', '2027-01-01T05:00:00+08:00', 'closed', '2026-12-31', true);
  check('us', '2027-01-01T22:30:00+08:00', 'holiday', '2027-01-01', false);
  check('us', '2027-01-09T02:00:00+08:00', 'open', '2027-01-08', true);
  check('us', '2027-01-11T02:00:00+08:00', 'closed', '2027-01-10', false);
  check('us', '2027-12-31T12:00:00-05:00', 'open', '2027-12-31', true);
});

test('US regular opening and closing follow both New York DST transitions', () => {
  for (const [date, openHour, closeHour] of [
    ['2027-03-12', '14:30', '21:00'],
    ['2027-03-15', '13:30', '20:00'],
    ['2027-11-05', '13:30', '20:00'],
    ['2027-11-08', '14:30', '21:00'],
  ]) {
    const start = Date.parse(`${date}T${openHour}:00Z`);
    const end = Date.parse(`${date}T${closeHour}:00Z`);
    check('us', start - 1, 'preopen', date, true);
    check('us', start, 'open', date, true);
    check('us', end - 1, 'open', date, true);
    check('us', end, 'closed', date, true);
  }
});

test('dated US early closes do not affect adjacent days or become holidays', () => {
  for (const date of ['2026-11-27', '2026-12-24', '2027-11-26']) {
    check('us', `${date}T17:59:59Z`, 'open', date, true);
    check('us', `${date}T18:00:00Z`, 'closed', date, true);
  }
  for (const [date, offset] of [['2027-07-02', '-04:00'], ['2027-12-23', '-05:00']]) {
    check('us', `${date}T13:00:00${offset}`, 'open', date, true);
  }
  for (const [date, offset] of [
    ['2026-12-25', '-05:00'], ['2027-01-18', '-05:00'], ['2027-02-15', '-05:00'],
    ['2027-03-26', '-04:00'], ['2027-05-31', '-04:00'], ['2027-06-18', '-04:00'],
    ['2027-07-05', '-04:00'], ['2027-09-06', '-04:00'], ['2027-11-25', '-05:00'],
    ['2027-12-24', '-05:00'],
  ]) {
    check('us', `${date}T12:00:00${offset}`, 'holiday', date, false);
  }
  check('us', '2027-11-27T02:00:00+08:00', 'closed', '2027-11-26', true);
});

test('JPX official holidays and both Tokyo session windows apply in 2027', () => {
  for (const date of [
    '2026-12-31', '2027-01-01', '2027-01-02', '2027-01-03', '2027-01-11',
    '2027-02-11', '2027-02-23', '2027-03-21', '2027-03-22', '2027-04-29',
    '2027-05-03', '2027-05-04', '2027-05-05', '2027-07-19', '2027-08-11',
    '2027-09-20', '2027-09-23', '2027-10-11', '2027-11-03', '2027-11-23', '2027-12-31',
  ]) {
    check('jp', `${date}T12:00:00+09:00`, 'holiday', date, false);
  }
  for (const [time, state] of [
    ['07:59:59', 'preopen'], ['08:00:00', 'open'], ['10:29:59', 'open'],
    ['10:30:00', 'break'], ['11:29:59', 'break'], ['11:30:00', 'open'],
    ['14:25:00', 'open'], ['14:29:59', 'open'], ['14:30:00', 'closed'],
  ]) {
    check('jp', `2027-01-04T${time}+08:00`, state, '2027-01-04', true);
  }
});

test('published extended hours leave core status and refresh cadence unchanged', () => {
  const cn = '2026-12-18';
  for (const [time, state] of [
    ['09:29:59', 'preopen'], ['09:30:00', 'open'], ['11:29:59', 'open'],
    ['11:30:00', 'break'], ['12:59:59', 'break'], ['13:00:00', 'open'],
    ['14:57:00', 'open'], ['14:59:59', 'open'], ['15:00:00', 'closed'],
    ['15:05:00', 'closed'], ['15:29:59', 'closed'],
  ]) {
    check('cn', `${cn}T${time}+08:00`, state, cn, true);
  }
  const overnight = new Date('2027-01-04T21:00:00-05:00');
  check('us', overnight, 'closed', '2027-01-04', true);
  assert.equal(marketRefreshDelay(['us'], overnight), 300000);
  assert.equal(marketRefreshDelay(['cn'], new Date('2026-12-18T15:15:00+08:00')), 300000);
});

test('unannounced dates stay unknown; adjacent verified dates remain eligible', () => {
  for (const time of ['2027-01-01T10:00:00+08:00', '2027-01-04T10:00:00+08:00', '2027-02-05T10:00:00+08:00']) {
    const clock = check('cn', time, 'unknown', time.slice(0, 10), null);
    assert.deepEqual(clock.reasonCodes, ['MARKET_CALENDAR_UNVERIFIED']);
  }
  check('us', '2028-01-03T12:00:00-05:00', 'unknown', '2028-01-03', null);
  check('jp', '2028-01-04T10:00:00+09:00', 'unknown', '2028-01-04', null);
  check('hk', '2027-01-04T10:00:00+08:00', 'unknown', '2027-01-04', null);
  assert.equal(isSingleMarketSession('2026-12-30', '2026-12-31', 'cn'), true);
  assert.equal(isSingleMarketSession('2026-12-31', '2027-01-01', 'cn'), false);
  assert.equal(isSingleMarketSession('2026-12-31', '2027-01-01', 'us'), false);
  assert.equal(isSingleMarketSession('2027-01-04', '2027-01-05', 'us'), true);
  assert.equal(isSingleMarketSession('2027-01-04', '2027-01-05', 'jp'), true);
});

test('2027 US core day counts match the exchange trading-days schedule', () => {
  const counts = Array(12).fill(0);
  let short = 0;
  for (let day = Date.UTC(2027, 0, 1, 17); day < Date.UTC(2028, 0, 1); day += 86400000) {
    if (!marketClock('us', day).isTradingDay) continue;
    counts[new Date(day).getUTCMonth()]++;
    if (marketClock('us', day + 2 * 3600000).marketState === 'closed') short++;
  }
  assert.deepEqual(counts, [19, 19, 22, 22, 20, 21, 21, 22, 21, 21, 21, 22]);
  assert.equal(short, 1);
});

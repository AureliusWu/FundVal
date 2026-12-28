import test from 'node:test';
import assert from 'node:assert/strict';
import { chinaDateKey, chinaTimeParts, marketClock } from '../js/runtime/market-clock.js';

const calendar = {
  version: 'synthetic-calendar-2026', valid_from: '2026-01-01', valid_until: '2026-12-31',
  holidays: ['2026-10-01'], early_closes: {},
};

test('one China clock handles UTC midnight boundaries, month/year and invalid instants', () => {
  assert.equal(chinaDateKey(Date.parse('2026-09-30T15:59:59.999Z')), '2026-09-30');
  assert.equal(chinaDateKey(Date.parse('2026-09-30T16:00:00.000Z')), '2026-10-01');
  assert.equal(chinaDateKey(Date.parse('2026-12-31T16:00:00.000Z')), '2027-01-01');
  assert.equal(chinaDateKey(NaN), null);
  assert.equal(chinaDateKey(null), null);
  assert.deepEqual(chinaTimeParts(Date.parse('2026-09-30T16:00:00Z')), { dateKey: '2026-10-01', weekday: 4, hour: 0, minute: 0, second: 0 });
});

test('a verified holiday overrides weekday opening hours', () => {
  const session = marketClock('cn', Date.parse('2026-10-01T10:00:00+08:00'), { calendar });
  assert.equal(session.marketState, 'holiday');
  assert.equal(session.calendarStatus, 'valid');
  assert.equal(session.isTradingDay, false);
});

test('expired, future or missing calendars cannot confidently label a weekday as open', () => {
  for (const input of [null, { ...calendar, valid_until: '2026-09-30' }, { ...calendar, valid_from: '2026-10-02' }]) {
    const session = marketClock('cn', Date.parse('2026-10-01T10:00:00+08:00'), { calendar: input });
    assert.equal(session.marketState, 'unknown');
    assert.equal(session.isTradingDay, null);
    assert.ok(session.reasonCodes.includes('MARKET_CALENDAR_UNVERIFIED'));
  }
});

test('exchange-local dates and DST are independent of the China calendar date', () => {
  const us = marketClock('us', Date.parse('2026-10-01T01:30:00+08:00'), { calendar: { ...calendar, holidays: [] } });
  assert.equal(us.dateKey, '2026-09-30');
  assert.equal(us.marketState, 'open');
  const winter = marketClock('us', Date.parse('2026-01-28T00:00:00+08:00'), { calendar: { ...calendar, holidays: [] } });
  assert.equal(winter.dateKey, '2026-01-27');
  assert.equal(winter.marketState, 'open');
});

test('verified early closes shorten the regular session without inventing holiday status', () => {
  const us = marketClock('us', Date.parse('2026-11-27T18:01:00Z'), { calendar: { ...calendar, holidays: [], early_closes: { '2026-11-27': 13 * 60 } } });
  assert.equal(us.marketState, 'closed');
  assert.equal(us.calendarStatus, 'valid');
});

test('a weekend base cannot be promoted into an adjacent single trading session', async () => {
  const { isSingleMarketSession } = await import('../js/runtime/market-clock.js');
  assert.equal(isSingleMarketSession('2026-09-26', '2026-09-28', 'cn'), false);
  assert.equal(isSingleMarketSession('2026-09-27', '2026-09-28', 'cn'), false);
  assert.equal(isSingleMarketSession('2026-09-28', '2026-09-29', 'cn'), true);
});

test('installed exchange calendars cover every published 2027 cash-stock holiday', () => {
  const dates = {
    cn: ["01-01", "01-02", "01-03", "02-05", "02-06", "02-07", "02-08", "02-09", "02-10", "02-11", "02-12", "02-13", "04-03", "04-04", "04-05", "05-01", "05-02", "05-03", "05-04", "05-05", "06-09", "09-15", "10-01", "10-02", "10-03", "10-04", "10-05", "10-06", "10-07"],
    us: ["01-01", "01-18", "02-15", "03-26", "05-31", "06-18", "07-05", "09-06", "11-25", "12-24"],
    jp: ["01-01", "01-02", "01-03", "01-11", "02-11", "02-23", "03-21", "03-22", "04-29", "05-03", "05-04", "05-05", "07-19", "08-11", "09-20", "09-23", "10-11", "11-03", "11-23", "12-31"],
  };
  const zone = { cn: '+08:00', us: '-05:00', jp: '+09:00' };
  for (const [market, holidays] of Object.entries(dates)) {
    for (const date of holidays) {
      // US selected instant is 11:00 ET in winter and noon in summer; both
      // are within cash trading hours. Assertions use the exchange-local date.
      const day = `2027-${date}`;
      const session = marketClock(market, Date.parse(`${day}T11:00:00${zone[market]}`));
      assert.equal(session.dateKey, day);
      assert.equal(session.calendarStatus, 'valid', `${market} ${day}`);
      assert.equal(session.marketState, 'holiday', `${market} ${day}`);
      assert.equal(session.isTradingDay, false);
    }
  }
});

test('installed calendars retain 2026 and verify 2027 reopenings without making up sessions on working weekends', () => {
  const cases = [
    ['cn', '2026-10-01T10:00:00+08:00', 'holiday', false],
    ['us', '2026-12-24T13:00:00-05:00', 'closed', true],
    ['jp', '2026-12-31T10:00:00+09:00', 'holiday', false],
    ['cn', '2026-12-31T10:00:00+08:00', 'open', true],
    ['cn', '2027-01-04T10:00:00+08:00', 'open', true],
    ['cn', '2027-02-04T10:00:00+08:00', 'open', true],
    ['cn', '2027-01-31T10:00:00+08:00', 'closed', false],
    ['cn', '2027-02-14T10:00:00+08:00', 'closed', false],
    ['cn', '2027-02-15T10:00:00+08:00', 'open', true],
    ['cn', '2027-05-08T10:00:00+08:00', 'closed', false],
    ['cn', '2027-09-26T10:00:00+08:00', 'closed', false],
    ['cn', '2027-10-08T10:00:00+08:00', 'open', true],
    ['cn', '2027-10-09T10:00:00+08:00', 'closed', false],
    ['us', '2027-01-04T10:00:00-05:00', 'open', true],
    ['us', '2027-12-31T15:59:59-05:00', 'open', true],
    ['jp', '2027-01-04T10:00:00+09:00', 'open', true],
    ['jp', '2027-01-04T11:30:00+09:00', 'break', true],
    ['jp', '2027-01-04T15:30:00+09:00', 'closed', true],
    ['jp', '2027-03-23T10:00:00+09:00', 'open', true],
  ];
  for (const [market, at, state, tradingDay] of cases) {
    const session = marketClock(market, Date.parse(at));
    assert.equal(session.calendarStatus, 'valid', `${market} ${at}`);
    assert.equal(session.marketState, state, `${market} ${at}`);
    assert.equal(session.isTradingDay, tradingDay, `${market} ${at}`);
  }
});

test('2027 US early close, year boundaries and DST honor local exchange time', () => {
  const before = marketClock('us', Date.parse('2027-11-26T17:59:59Z'));
  const after = marketClock('us', Date.parse('2027-11-26T18:00:00Z'));
  assert.equal(before.dateKey, '2027-11-26');
  assert.equal(before.marketState, 'open');
  assert.equal(after.marketState, 'closed');
  assert.equal(after.isTradingDay, true);
  assert.equal(after.calendarStatus, 'valid');
  const crossYear = marketClock('us', Date.parse('2027-01-01T03:00:00+08:00'));
  assert.equal(crossYear.dateKey, '2026-12-31');
  assert.equal(crossYear.marketState, 'open');
  for (const at of ['2027-03-12T14:30:00Z', '2027-03-15T13:30:00Z', '2027-11-08T14:30:00Z']) {
    const session = marketClock('us', Date.parse(at));
    assert.equal(session.minute, 570, at);
    assert.equal(session.marketState, 'open', at);
    assert.equal(session.calendarStatus, 'valid', at);
  }
});

test('installed calendars fail closed outside the verified range and never infer unrelated markets', () => {
  for (const [market, at] of [
    ['cn', '2028-01-04T10:00:00+08:00'], ['us', '2028-01-04T10:00:00-05:00'], ['jp', '2028-01-04T10:00:00+09:00'],
    ['hk', '2027-01-04T10:00:00+08:00'], ['kr', '2027-01-04T10:00:00+09:00'], ['gold', '2027-01-04T10:00:00+08:00'],
    ['qdii', '2027-01-04T10:00:00+08:00'],
  ]) {
    const session = marketClock(market, Date.parse(at));
    assert.equal(session.marketState, 'unknown', `${market} ${at}`);
    assert.equal(session.calendarStatus, 'unverified');
    assert.equal(session.calendarVersion, null);
    assert.equal(session.isTradingDay, null);
    assert.ok(session.reasonCodes.includes('MARKET_CALENDAR_UNVERIFIED'));
  }
});

test('2027 calendar admission does not relax the conservative one-session valuation boundary', async () => {
  const { isSingleMarketSession } = await import('../js/runtime/market-clock.js');
  assert.equal(isSingleMarketSession('2026-12-31', '2027-01-04', 'cn'), false);
  assert.equal(isSingleMarketSession('2027-02-04', '2027-02-15', 'cn'), false);
  assert.equal(isSingleMarketSession('2027-01-04', '2027-01-05', 'cn'), true);
  assert.equal(isSingleMarketSession('2027-11-26', '2027-11-29', 'us'), true);
});

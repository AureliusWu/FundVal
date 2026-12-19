import { expect, test } from '@playwright/test';

const ORIGIN = `http://127.0.0.1:${Number(process.env.FUNDVAL_E2E_PORT || 4173)}`;
const NOW = new Date('2026-12-18T14:00:00+08:00');
const domestic = (change, target = '2026-12-18', base = '2026-12-17') => ({
  kind: 'intraday_estimate', status: 'ok', source: 'sinan-estimate-proxy', est_realtime: target === '2026-12-18',
  base_nav: 2, base_nav_date: base, value_nav: 2 * (1 + change / 100),
  value_change: change, value_date: target, source_time: target + (target === '2026-12-18' ? 'T13:59:00+08:00' : 'T14:01:00+08:00'),
});
const official = (change, value, target = '2026-12-16', base = '2026-12-15') => ({
  kind: 'official_nav', status: 'latest_official', source: 'eastmoney_official_nav',
  base_nav: base == null ? null : 2, base_nav_date: base, value_nav: value,
  value_change: change, value_date: target, source_time: target,
  diagnostics: { primary_reason: 'upstream_empty' },
});

const fixtures = {
  '000001': ['合成全球科技指数证券投资基金 QDII（长名称测试份额）', official(2.53, 2.0506)],
  '000002': ['合成境内基金 A', domestic(1.31)],
  '000003': ['合成境内基金 B', domestic(0)],
  '000004': ['合成境内基金 C', domestic(-0.42)],
  '000005': ['合成境内昨日估算', domestic(6, '2026-12-17', '2026-12-16')],
  '000006': ['合成仅有单位净值 QDII', official(null, 1.9754, '2026-12-16', null)],
  '000007': ['合成当日正式 QDII', official(3, 2.06, '2026-12-18', '2026-12-17')],
  '000008': ['合成数据不可用', { kind: 'unavailable', status: 'unavailable', source: 'unavailable',
    diagnostics: { primary_reason: 'upstream_empty' } }],
};

test('today sorting stays comparable; dated NAV and older estimates remain reference data on narrow screens', async ({ context, page }) => {
  await page.setViewportSize({ width: 320, height: 760 });
  await page.clock.setFixedTime(NOW);
  await context.addInitScript(({ origin, rows }) => {
    if (window === window.top && location.origin === origin && !localStorage.getItem('fuyu_holdings_v3')) {
      localStorage.setItem('fuyu_holdings_v1', JSON.stringify(rows));
    }
  }, { origin: ORIGIN, rows: Object.entries(fixtures).map(([code, [name]]) =>
    ({ code, name, shares: code === '000006' ? 0 : 100, cost: 1, deleted: false, ts: +NOW - 1000 })) });
  await context.route('**/*', route => {
    const url = new URL(route.request().url());
    const endpoint = url.pathname.replace(/^\/__fundval_dev/, '');
    if (endpoint === '/estimates') {
      const codes = url.searchParams.get('codes').split(',');
      return route.fulfill({ json: {
        status: 'degraded', source: 'sinan-estimate-proxy', fetched_at: NOW.toISOString(),
        items: codes.map(code => ({ code, name: fixtures[code][0], ...fixtures[code][1] })),
      } });
    }
    if (endpoint === '/holdings') return route.fulfill({ json: { status: 'unavailable', items: [] } });
    return url.origin === ORIGIN ? route.continue() : route.abort('blockedbyclient');
  });

  await page.goto('/');
  const today = page.getByRole('region', { name: '今日估算', exact: true });
  const reference = page.getByRole('region', { name: '参考数据', exact: true });
  const order = region => region.locator('.fund-code');
  const card = code => page.locator(`#fund-toggle-${code}`);
  const sort = page.getByRole('button', { name: /今日估算涨跌，当前/ });
  await expect(today.getByRole('heading')).toContainText('2026-12-17 → 2026-12-18');
  await expect(order(today)).toHaveText(['000002', '000003', '000004']);
  await expect(order(reference)).toHaveCount(5);
  const initialReference = await order(reference).allTextContents();
  for (const code of ['000001', '000005', '000006', '000007', '000008']) expect(initialReference).toContain(code);
  await expect(card('000001').locator('.quote-metric')).toHaveText('正式净值涨跌');
  await expect(card('000001').locator('time')).toHaveText('2026-12-16');
  await expect(card('000001').locator('.fund-pct')).toHaveText('+2.53%');
  await expect(card('000005').locator('.quote-metric')).toHaveText('历史区间变动');
  await expect(card('000005').locator('.fund-pct')).toHaveText('+6.00%');
  await expect(card('000006').locator('.quote-metric')).toHaveText('正式单位净值');
  await expect(card('000006').locator('.fund-pct')).toHaveText('1.9754');
  await expect(card('000007').locator('time')).toHaveText('2026-12-18');
  await expect(card('000008').locator('.fund-pct')).toHaveText('--');
  await expect(card('000003').locator('.fund-pct')).toHaveText('+0.00%');

  await sort.focus();
  await page.keyboard.press('Enter');
  await expect(sort).toHaveAccessibleName(/当前升序/);
  await expect(sort).toBeFocused();
  await expect(order(today)).toHaveText(['000004', '000003', '000002']);
  await expect(order(reference)).toHaveText(initialReference);
  await page.keyboard.press('Space');
  await expect(order(today)).toHaveText(['000002', '000003', '000004']);

  const officialToggle = card('000001');
  await officialToggle.focus();
  await page.keyboard.press('Enter');
  await expect(officialToggle).toHaveAttribute('aria-expanded', 'true');
  await expect(officialToggle).toBeFocused();
  await expect(page.locator('#fund-detail-000001')).toContainText('最新正式净值变动');

  for (const width of [320, 390]) {
    await page.setViewportSize({ width, height: 760 });
    await expect(officialToggle.locator('time')).toBeVisible();
    expect(await page.evaluate(() => {
      const pageFits = document.documentElement.scrollWidth <= window.innerWidth;
      const cardFits = [...document.querySelectorAll('.fund-card-toggle')]
        .every(node => node.scrollWidth <= node.clientWidth + 1);
      return pageFits && cardFits;
    })).toBe(true);
  }
});

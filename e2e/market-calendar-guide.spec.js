import { expect, test } from '@playwright/test';

const origin = `http://127.0.0.1:${process.env.FUNDVAL_E2E_PORT || 4173}`;

test('market hours reference is separate from the real cash clock on a narrow screen', async ({ context, page }) => {
  await context.route('**/*', route => {
    const url = new URL(route.request().url());
    return url.origin === origin && !url.pathname.startsWith('/__fundval_dev/')
      ? route.continue()
      : route.abort();
  });
  await page.setViewportSize({ width: 320, height: 736 });
  await page.clock.setFixedTime(new Date('2026-12-18T15:15:00+08:00'));
  await page.goto('/');
  await expect(page.locator('#mkt-status')).toHaveText('已收盘');

  const heading = page.getByText('常规交易时段与盘后说明', { exact: true });
  const note = page.locator('.market-hours-note');
  await expect(note).not.toHaveAttribute('open');
  await heading.focus();
  await page.keyboard.press('Enter');
  await expect(note).toHaveAttribute('open', '');
  await expect(note.getByText(/沪深 A 股及 ETF.*15:05–15:30/)).toBeVisible();
  await expect(note.getByText(/NYSE Arca 和 Nasdaq.*23\/5/)).toBeVisible();
  await expect(note.getByText(/不代表基金可申赎、净值已公布/)).toBeVisible();
  expect(await note.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true);

  await page.clock.setFixedTime(new Date('2027-01-04T10:00:00+08:00'));
  await page.reload();
  await expect(page.locator('#mkt-status')).toHaveText('交易日待确认');
  await expect(note).not.toHaveAttribute('open');
});

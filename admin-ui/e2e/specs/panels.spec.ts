import { PANELS, adminRest, boot, cell, expect, openPanel, row, test, tradingState } from './fixtures';

// T-0195 acceptance: every panel renders the venue's current state when it opens, and updates live as
// the state changes — driven by admin mutations made through the venue's REST API, behind the UI.
// Runs in both modes (ADMIN_UI_MODE=dev|prod) against the same app definition's tables.

const AAPL = '1';

test('every panel opens with the venue state already in it', async ({ page }) => {
  await boot(page);
  const cases: Array<[string, string, string]> = [
    [PANELS.overview, 'Market Overview', AAPL],
    [PANELS.instruments, 'Instruments', AAPL],
    [PANELS.firms, 'Firms', '1'],
    [PANELS.config, 'Runtime Config', 'risk.max-daily-qty'],
  ];
  for (const [id, title, key] of cases) {
    const panel = await openPanel(page, id, title);
    await expect(row(panel, key)).toBeVisible();
  }
  for (const [id, title] of [
    [PANELS.groups, 'Instrument Groups'],
    [PANELS.accounts, 'Accounts'],
    [PANELS.sessions, 'Sessions'],
    [PANELS.killSwitch, 'Kill Switches'],
    [PANELS.book, 'Order Book'],
    [PANELS.tradeStats, 'Trade Stats'],
  ] as const) {
    await openPanel(page, id, title); // renders (possibly empty) without a subscribe error
  }
});

test('the feed health view shows the lag and gap of every venue source', async ({ page }) => {
  await boot(page);
  const overview = await openPanel(page, PANELS.overview, 'Market Overview');
  const feed = row(overview, 'feed');
  for (const column of ['eventLogLag', 'commandLogLag', 'eventLogGap', 'commandLogGap', 'sinkAccepting']) {
    await expect(cell(feed, column)).not.toBeEmpty();
  }
});

test('a halt made behind the UI appears on the instrument status panel, live', async ({ page, request }) => {
  await boot(page);
  const overview = await openPanel(page, PANELS.overview, 'Market Overview');
  const status = cell(row(overview, AAPL), 'tradingState');
  await expect(status).not.toHaveText('HALTED');

  await tradingState(request, 'AAPL', 'halt', 'e2e: halted behind the UI');
  await expect(status).toHaveText('HALTED');

  await tradingState(request, 'AAPL', 'resume', 'e2e: resumed');
  await expect(status).not.toHaveText('HALTED');
});

test('a config change made behind the UI appears on the config panel, live', async ({ page, request }) => {
  await boot(page);
  const config = await openPanel(page, PANELS.config, 'Runtime Config');
  const value = cell(row(config, 'risk.max-daily-qty'), 'value');

  await adminRest(request, 'PUT', '/admin/config/risk.max-daily-qty', { value: 777777, reason: 'e2e: behind the UI' });
  await expect(value).toHaveText('777777');

  await adminRest(request, 'DELETE', '/admin/config/risk.max-daily-qty', { reason: 'e2e: back to baseline' });
  await expect(value).not.toHaveText('777777');
});

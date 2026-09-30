import { PANELS, boot, cell, expect, openPanel, row, test } from './fixtures';

// T-0195 acceptance: a command issued from a panel goes to the venue's typed admin REST API with the
// operator's reason, and its effect appears in the panel within the freshness target (~1 s, ADR-037
// open question 2); a rejection shows the API's structured error code.

const AAPL = '1';

test('halting from the panel, with a reason, shows HALTED in the same panel', async ({ page }) => {
  await boot(page);
  const overview = await openPanel(page, PANELS.overview, 'Market Overview');
  const instrument = row(overview, AAPL);

  await instrument.click({ button: 'right' });
  await page.getByRole('menuitem', { name: 'Halt' }).click();
  const form = page.locator('.sc-command-form');
  await form.getByLabel('Reason').fill('e2e: halted from the panel');
  await form.getByRole('button', { name: /submit|halt/i }).click();

  await expect(cell(instrument, 'tradingState')).toHaveText('HALTED', { timeout: 5_000 });

  await instrument.click({ button: 'right' });
  await page.getByRole('menuitem', { name: 'Resume' }).click();
  await form.getByLabel('Reason').fill('e2e: resumed from the panel');
  await form.getByRole('button', { name: /submit|resume/i }).click();
  await expect(cell(instrument, 'tradingState')).not.toHaveText('HALTED', { timeout: 5_000 });
});

test('a config change the venue rejects shows its error code on the form', async ({ page }) => {
  await boot(page);
  const config = await openPanel(page, PANELS.config, 'Runtime Config');
  const levels = row(config, 'risk.max-daily-qty');

  await levels.click({ button: 'right' });
  await page.getByRole('menuitem', { name: 'Set' }).click();
  const form = page.locator('.sc-command-form');
  await form.getByLabel('Value').fill('not-a-number');
  await form.getByLabel('Reason').fill('e2e: bad value');
  await form.getByRole('button', { name: /submit|set/i }).click();

  await expect(form).toContainText('TYPE_MISMATCH');
});

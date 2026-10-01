import { type Locator, type Page } from '@playwright/test';

import { PANELS, boot, cell, expect, openPanel, row, test } from './fixtures';

/** Open a row action's command form (the row's ids prefilled) from the row's context menu. */
async function openCommand(page: Page, target: Locator, action: string, title: string): Promise<Locator> {
  await target.click({ button: 'right' });
  await page.locator(`[role="menuitem"][data-action="${action}"]`).click();
  const form = page.getByRole('form', { name: title });
  await expect(form).toBeVisible();
  return form;
}

/** Run a row action whose only free parameter is the reason. */
async function runCommand(page: Page, target: Locator, action: string, title: string, reason: string): Promise<void> {
  const form = await openCommand(page, target, action, title);
  await form.getByRole('textbox', { name: 'Reason' }).fill(reason);
  await form.getByRole('button', { name: title }).click();
}

// T-0195 acceptance: a command issued from a panel goes to the venue's typed admin REST API with the
// operator's reason, and its effect appears in the panel within the freshness target (~1 s, ADR-037
// open question 2); a rejection shows the API's structured error code.

const AAPL = '1';

test('halting from the panel, with a reason, shows HALTED in the same panel', async ({ page }) => {
  await boot(page);
  const overview = await openPanel(page, PANELS.overview, 'Market Overview');
  const instrument = row(overview, AAPL);

  await runCommand(page, instrument, 'halt', 'Halt Trading', 'e2e: halted from the panel');
  // The ~1 s freshness target (ADR-037 open question 2): command → venue → feed → panel.
  await expect(cell(instrument, 'tradingState')).toHaveText('HALTED', { timeout: 2_000 });

  await runCommand(page, instrument, 'resume', 'Resume Trading', 'e2e: resumed from the panel');
  await expect(cell(instrument, 'tradingState')).not.toHaveText('HALTED', { timeout: 2_000 });
});

test('a config change the venue rejects shows its error code on the form', async ({ page }) => {
  await boot(page);
  const config = await openPanel(page, PANELS.config, 'Runtime Config');
  const levels = row(config, 'risk.max-daily-qty');

  const form = await openCommand(page, levels, 'set', 'Set Config');
  await form.getByRole('textbox', { name: 'Value' }).fill('not-a-number');
  await form.getByRole('textbox', { name: 'Reason' }).fill('e2e: bad value');
  await form.getByRole('button', { name: 'Set Config' }).click();

  // The venue's structured code reaches the operator, on the field it names.
  await expect(form.getByRole('textbox', { name: 'Value' })).toHaveAttribute('aria-invalid', 'true');
  await expect(page.getByRole('dialog')).toContainText('TYPE_MISMATCH: expected long');
});

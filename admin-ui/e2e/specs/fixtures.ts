import { type APIRequestContext, type Locator, type Page, test as base, expect } from '@playwright/test';

// T-0195 shared helpers. Selectors follow WebUI's own e2e suites (client/apps/demo/e2e-system,
// client/apps/dev-harness/e2e): the shell's connection state, the panel catalog ("Add Panel"),
// `[data-sc-panel="<id>"]` panels, pooled grid rows `.sc-row[data-key]` and cells
// `.sc-cell[data-col="<column>"]`.

const MONOLITH = `http://localhost:${process.env.MONOLITH_PORT ?? '8090'}`;
export const VENUE = process.env.MARKET_ADMIN_URL ?? 'http://localhost:8080';
export const ADMIN_KEY = process.env.MARKET_ADMIN_KEY ?? 'e2e-admin-key';

/** The market app's panels (admin-ui/webui/generate-definitions.py). */
export const PANELS = {
  overview: 'panel.market-overview',
  instruments: 'panel.instruments',
  groups: 'panel.instrument-groups',
  firms: 'panel.firms',
  accounts: 'panel.accounts',
  sessions: 'panel.sessions',
  config: 'panel.config',
  killSwitch: 'panel.kill-switch',
  book: 'panel.book',
  tradeStats: 'panel.trade-stats',
} as const;

async function resetWorkspace(request: APIRequestContext): Promise<void> {
  const res = await request.post(`${MONOLITH}/dev/workspace/reset`);
  if (!res.ok()) {
    throw new Error(`workspace reset failed: ${String(res.status())}`);
  }
}

export const test = base.extend<{
  // eslint-disable-next-line @typescript-eslint/no-invalid-void-type
  workspaceReset: void;
}>({
  workspaceReset: [
    async ({ request }, use) => {
      await resetWorkspace(request);
      await use();
    },
    { auto: true },
  ],
});

export { expect };

/** Boot the shell to a connected, rendered state. */
export async function boot(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 30_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true');
}

/**
 * Show a panel: bring its tab to the front if it is already open (panels share a tab group, and a
 * background tab does not render), else open it from the catalog (an unknown app starts empty).
 */
export async function openPanel(page: Page, panelId: string, title: string): Promise<Locator> {
  const panel = page.locator(`[data-sc-panel="${panelId}"]`);
  const tab = page.locator('.sc-panel-tab', { hasText: title });
  if (!(await panel.isVisible()) && (await tab.count()) > 0) {
    await tab.first().click(); // already open in a tab group: bring it to the front
  }
  if (!(await panel.isVisible())) {
    await closeDrawers(page);
    await page.getByRole('button', { name: 'Add Panel' }).click();
    const catalog = page.locator('.sc-catalog-dialog');
    await catalog.waitFor();
    await catalog.getByText(title, { exact: true }).click();
    await closeDrawers(page);
  }
  await expect(panel).toBeVisible();
  return panel;
}

/**
 * Close the catalog (a right-hand drawer) or any other drawer, and WAIT until it is gone: its body
 * keeps intercepting pointer events through the closing animation (WebUI dev-harness fixtures).
 */
async function closeDrawers(page: Page): Promise<void> {
  const drawer = page.locator('.ant-drawer-body');
  if ((await drawer.count()) === 0) {
    return;
  }
  const close = page.locator('.ant-drawer-open .ant-drawer-close');
  if ((await close.count()) > 0) {
    await close.first().click();
  } else {
    await page.keyboard.press('Escape');
  }
  await drawer.first().waitFor({ state: 'hidden', timeout: 10_000 }).catch(() => undefined);
  await expect(page.locator('.ant-drawer-open')).toHaveCount(0);
}

/** The live row with key `key` in a panel's grid (optionally a named view of a multi-view panel). */
export function row(panel: Locator, key: string): Locator {
  return panel.locator(`.sc-row[data-key="${key}"]`);
}

/** One cell of a row. */
export function cell(rowLocator: Locator, column: string): Locator {
  return rowLocator.locator(`.sc-cell[data-col="${column}"]`);
}

/**
 * Changes an instrument's matching trading state behind the UI, through the venue's sequenced,
 * symbol-keyed route (the typed `/admin/instruments/{id}/halt` sets only the pre-trade flag).
 */
export async function tradingState(
  request: APIRequestContext,
  symbol: string,
  action: 'halt' | 'resume',
  reason: string,
): Promise<void> {
  const res = await request.post(`${VENUE}/admin/instruments/${symbol}/${action}?reason=${encodeURIComponent(reason)}`, {
    headers: { 'X-Admin-Key': ADMIN_KEY },
  });
  if (!res.ok()) {
    throw new Error(`${action} ${symbol} → ${String(res.status())}: ${await res.text()}`);
  }
}

/** Calls the venue's typed admin REST API directly (to mutate state behind the UI's back). */
export async function adminRest(
  request: APIRequestContext,
  method: 'POST' | 'PUT' | 'DELETE',
  path: string,
  body: Record<string, unknown>,
): Promise<void> {
  const res = await request.fetch(`${VENUE}${path}`, {
    method,
    headers: { 'X-Admin-Key': ADMIN_KEY, 'Content-Type': 'application/json' },
    data: body,
  });
  if (!res.ok()) {
    throw new Error(`${method} ${path} → ${String(res.status())}: ${await res.text()}`);
  }
}

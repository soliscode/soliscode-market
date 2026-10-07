import { FixClient } from './fix-client';
import { PANELS, adminRest, boot, cell, expect, openPanel, row, test } from './fixtures';

// T-0195 acceptance, the remaining panels: each updates live as the venue state changes — order flow
// for the book and trade stats (two firms crossing over FIX, so self-match prevention does not
// apply), admin mutations behind the UI for the kill switches, firms and instruments.

const OE_PORT = Number(process.env.VENUE_OE_PORT ?? '9880');
const AAPL = '1';
const UNUSED_ACCOUNT = 9_903;

test('the order book and trade stats follow live order flow', async ({ page }) => {
  await boot(page);
  let stats = await openPanel(page, PANELS.tradeStats, 'Trade Stats');
  const existing = row(stats, AAPL);
  const tradesBefore = (await existing.count()) > 0 ? Number(await cell(existing, 'tradeCount').textContent()) : 0;
  let book = await openPanel(page, PANELS.book, 'Order Book');

  const buyer = await FixClient.logon('localhost', OE_PORT, 'TBCLIENT1', 'TBMARKET');
  const seller = await FixClient.logon('localhost', OE_PORT, 'TBCLIENT2', 'TBMARKET');
  try {
    const bid = `e2e-b-${String(Date.now())}`;
    await buyer.limitOrder(bid, 'AAPL', 'BUY', 7, 95);
    await expect(cell(row(book, AAPL), 'bid1Qty')).toHaveText('7');

    const ask = `e2e-s-${String(Date.now())}`;
    await seller.limitOrder(ask, 'AAPL', 'SELL', 7, 95);
    await buyer.execReport(bid, 'F');
    await expect(cell(row(book, AAPL), 'bid1Qty')).not.toHaveText('7');
    stats = await openPanel(page, PANELS.tradeStats, 'Trade Stats');
    await expect(cell(row(stats, AAPL), 'tradeCount')).toHaveText(String(tradesBefore + 1));
    await expect(cell(row(stats, AAPL), 'lastQty')).toHaveText('7');
    book = await openPanel(page, PANELS.book, 'Order Book');
    await expect(book).toBeVisible();
  } finally {
    buyer.close();
    seller.close();
  }
});

test('a kill switch appears on the kill switches panel and its release removes it', async ({ page, request }) => {
  await boot(page);
  const blocks = await openPanel(page, PANELS.killSwitch, 'Kill Switches');
  const block = row(blocks, `ACCOUNT:${String(UNUSED_ACCOUNT)}`);

  await request.post(`http://localhost:8080/admin/kill-switch/account/${String(UNUSED_ACCOUNT)}?reason=e2e`, {
    headers: { 'X-Admin-Key': process.env.MARKET_ADMIN_KEY ?? 'e2e-admin-key' },
  });
  await expect(block).toBeVisible();

  await request.post(`http://localhost:8080/admin/kill-switch/account/${String(UNUSED_ACCOUNT)}/unblock?reason=e2e`, {
    headers: { 'X-Admin-Key': process.env.MARKET_ADMIN_KEY ?? 'e2e-admin-key' },
  });
  await expect(block).toHaveCount(0);
});

test('suspending a firm and halting order entry show on the firms and instruments panels', async ({ page, request }) => {
  await boot(page);
  const firms = await openPanel(page, PANELS.firms, 'Firms');
  const beta = cell(row(firms, '2'), 'suspended');
  const betaBefore = (await beta.textContent()) ?? '';
  await adminRest(request, 'POST', '/admin/firms/2/suspend', { reason: 'e2e: suspend' });
  await expect(beta).not.toHaveText(betaBefore);
  await adminRest(request, 'POST', '/admin/firms/2/resume', { reason: 'e2e: resume' });
  await expect(beta).toHaveText(betaBefore);

  const instruments = await openPanel(page, PANELS.instruments, 'Instruments');
  const halted = cell(row(instruments, AAPL), 'halted');
  const haltedBefore = (await halted.textContent()) ?? '';
  await adminRest(request, 'POST', `/admin/instruments/${AAPL}/halt`, { reason: 'e2e: pre-trade halt' });
  await expect(halted).not.toHaveText(haltedBefore);
  await adminRest(request, 'POST', `/admin/instruments/${AAPL}/resume`, { reason: 'e2e: resume' });
  await expect(halted).toHaveText(haltedBefore);
});

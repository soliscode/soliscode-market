import { defineConfig, devices } from '@playwright/test';

// T-0195: the market admin panels in the real WebUI shell, end to end: a Topology B venue, the WebUI
// monolith serving the market's app definition, and WebUI's demo shell (a generic interpreter of
// whatever definition the monolith serves), driven in Chromium.
//
//   ADMIN_UI_MODE=dev  (default) the venue data-source plugin over the venue's queues — no Kafka
//   ADMIN_UI_MODE=prod           the market event feed publishing to $KAFKA_BOOTSTRAP_SERVERS, and the
//                                stock soliscode.kafka-consumer
//
// WEBUI_REPO points at a soliscode-webui checkout: the monolith serves no UI, so the shell is built and
// previewed from its client/apps/demo, pointed at this monolith with VITE_SWP_URL (WebUI #219; a ws://
// URL, which also sets the preview's CSP connect-src). `vite preview` reads its config once: kill a
// leftover preview on :4174 before a run that follows a change here.
const mode = process.env.ADMIN_UI_MODE ?? 'dev';
const webuiRepo = process.env.WEBUI_REPO ?? `${process.env.HOME}/aidev/webui`;
const monolithPort = process.env.MONOLITH_PORT ?? '8090';

export default defineConfig({
  testDir: './specs',
  timeout: 90_000,
  expect: { timeout: 20_000 },
  fullyParallel: false,
  // One worker: the specs share one venue, one monolith and one owner-scoped workspace.
  workers: 1,
  retries: 0,
  reporter: 'list',
  use: { baseURL: 'http://localhost:4174', trace: 'retain-on-failure' },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  webServer: [
    {
      command: `./stack.sh ${mode}`,
      url: `http://localhost:${monolithPort}/actuator/health`,
      reuseExistingServer: false,
      timeout: 180_000,
    },
    {
      command: `cd ${webuiRepo}/client && pnpm -w run build && cd apps/demo && pnpm preview`,
      url: 'http://localhost:4174/',
      env: { VITE_SWP_URL: `ws://localhost:${monolithPort}/swp` },
      reuseExistingServer: false,
      timeout: 240_000,
    },
  ],
});

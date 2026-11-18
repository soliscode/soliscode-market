# admin-ui

SolisCode WebUI plugins for the venue admin interface. This module builds a shaded
`admin-ui-<version>-plugin.jar` that the **WebUI monolith server** discovers from its plugin
directory and loads in an isolated, child-first classloader. The WebUI SPI (`webui-datasource-spi`,
`webui-common`) is `provided`: a plugin links the server's copy and never bundles its own.

The UI server itself is **not** built here. It is the `webui-monolith-app` fat jar, run as its own
process — never inside a venue JVM (constitution N-04, ADR-037 rule I-4).

How the admin UI gets its data (ADR-037, amended by T-0196):

| Mode | Live data | Commands |
|------|-----------|----------|
| **Dev** (Topology B venue + monolith on one host, no Kafka) | The **venue data-source plugin** from this module (T-0198) embeds `market-event-feed-core` and reads the venue's Chronicle queues read-only | Typed admin REST API |
| **Production** | The `market-event-feed` process (T-0197) publishes Kafka state topics; the stock `soliscode.kafka-consumer` plugin reads them | Typed admin REST API |

> Status: the venue data-source plugin (`soliscode.market-venue`, T-0198) serves every feed table; the
> admin command plugin (`soliscode.market-admin`), the app definitions and the panels came with T-0195.

## 1. Get the WebUI framework (a release)

The build depends on a **release** of the framework (webui ADR-0043): one immutable `0.1.N` for every
artifact, tagged `v0.1.N`, listed in the framework's `RELEASES.md`. The version is the root POM's
`webui.version` (currently `0.1.3`). The plugin's declared SPI version is set separately in `admin-ui/pom.xml`
(`solis.spi.version`, currently `0.5.0`; the host runs 0.6.0 as of webui 0.1.3, unchanged since 0.1.2; the action SPI, `solis.action.spi.version`, is 1.0.0 as of 0.1.3): SPI versions are independent of the artifact version.

Releases are published to a repository that the POM does not name. Declare it once in
`~/.m2/settings.xml` with the `webui-release` profile from the framework's
`docs/consuming/README.md` §1. Today that's a local repository at `~/.soliscode/maven-repo`; when it
moves, only that URL changes. There is nothing to build or `mvn install` from a framework checkout.

Every release carries sources and javadoc jars. The SPI's contracts live in its javadoc, so attach
them in your IDE.

## 2. Build the plugin jar

```bash
mvn -pl admin-ui -am verify
# → admin-ui/target/admin-ui-0.1-SNAPSHOT-plugin.jar
```

`verify` also runs the WebUI SPI conformance kit against the plugin and the packaging IT
(`AdminUiPluginJarIT`). The IT checks the manifest's `SolisCode-SPI-Version` equals
`solis.spi.version`, that no SPI classes (or SLF4J) were shaded in, and then loads the jar through the
host's real `PluginDiscovery`, asserting every plugin's descriptor SPI version equals the manifest's
(the host compares them for **equality**).

## 3. Run the monolith (`webui-run` profile)

```bash
mvn -pl admin-ui -P webui-run process-resources     # fetches the monolith (and the Kafka plugin bundle) to admin-ui/target/webui/
mkdir -p /tmp/webui-plugins && cp admin-ui/target/admin-ui-0.1-SNAPSHOT-plugin.jar /tmp/webui-plugins/
WEBUI_PLUGINS_DIR=/tmp/webui-plugins \
  java -jar admin-ui/target/webui/webui-monolith-app.jar \
       --spring.profiles.active=dev --server.port=8090
```

- **`WEBUI_PLUGINS_DIR`** (`webui.plugins.dir`): directory of plugin jars, matched as `*.jar`
  non-recursively and discovered at startup. Put the admin-ui plugin jar here, and for production also
  the stock plugins. A plugin bundle is the `plugin` classifier of its artifact, which nothing resolves
  transitively. The `webui-run` profile fetches the Kafka one
  (`com.soliscode.webui:webui-plugin-kafka:${webui.version}:jar:plugin`) to
  `admin-ui/target/webui/plugins/webui-plugin-kafka.jar`; fetch `webui-plugin-rest`'s the same way
  (`mvn dependency:copy`) if you need it. Don't copy bundles out of `~/.m2` by path.
- **`--spring.profiles.active=dev`**: accept-all authentication. It is dev-only and the server rejects
  it under the `prod` profile. Real deployments set `webui.oidc.issuer` / `audience` / `jwks-uri`.
- **`--server.port=8090`**: the monolith defaults to **8080**, and so does a venue's embedded server
  (no `server.port` override), so on one host move one of them.
- Audit persistence defaults to in-memory H2 (`WEBUI_DB_URL`, `WEBUI_DB_USER`, `WEBUI_DB_PASSWORD`
  for PostgreSQL).

### Dev mode: Chronicle JVM flags

The venue data-source plugin (T-0198) reads Chronicle queues inside the monolith JVM, and Chronicle
needs JDK-internal access. Launch the monolith with the same flags the venue uses:

```bash
java --sun-misc-unsafe-memory-access=allow \
     --add-exports java.base/jdk.internal.ref=ALL-UNNAMED \
     --add-opens java.base/jdk.internal.misc=ALL-UNNAMED \
     --add-opens java.base/sun.nio.ch=ALL-UNNAMED \
     --add-opens java.base/java.lang.reflect=ALL-UNNAMED \
     --add-opens java.base/java.lang=ALL-UNNAMED \
     -jar admin-ui/target/webui/webui-monolith-app.jar --spring.profiles.active=dev --server.port=8090
```

Dev mode is **not approved for a production venue host** (ADR-037 §2 "Scope by mode"): the projection
work shares the WebUI JVM on the venue's host.

## 4. The venue data-source plugin (dev mode)

`soliscode.market-venue` embeds `market-event-feed-core` and serves each feed entity as a live table
(SUBSCRIBE and SNAPSHOT). It reads the venue's queues **read-only**, waits for any that do not exist
yet (never creating them), keeps no checkpoint, and cold-starts on every plugin start.

| Config key | Meaning | Default |
|------------|---------|---------|
| `commandLogDir` | the venue's `market.persistence.command-log-path` | required |
| `eventLogDir` | the venue's `market.persistence.event-log-path` (the book-changed log lives below it) | required |
| `adminBroadcastDir` | the venue's admin broadcast queue directory = its `market.admin.broadcast.log-path` (see below) | required |
| `statusIntervalMs` | refresh interval of the `feed-status` table | `1000` |
| `adminRestBaseUrl` | the admin-active process's base URL; reference tables are rebuilt from its typed `GET /admin/…` on every cold start | none: broadcast only, YAML boot seeds missing |
| `adminApiKey` | `X-Admin-Key` for those reads (keep it out of the repository) | none |
| `adminRestTimeoutMs` | per-request timeout of those reads | `5000` |
| `table.<tableId>` | the feed entity a table maps to | the table id |

Tables map to entities **by table id** (or a `table.<tableId>` override). This is a choice, not a
limitation: the market's tables are named after the feed's entities, so the dev source needs no
per-table settings, while the production definition's tables carry `sourceOptions.topic` for the
Kafka consumer. The plugin ignores `sourceOptions`. Rows carry their key columns as fields. Entities
served:

- `feed-status`, key `feed`: `sinkAccepting`, `lastCommitTs`, `projectionErrors`, and per source
  (`commandLog…`, `adminBroadcast…`, `eventLog…`, `bookChanged…`) `Open`, `Pos`, `Lag`, `Gap`.
- Reference data (T-0189), one row per entity with every field of the venue's entity JSON
  flattened into columns (nested objects → camelCase-prefixed columns, sets → sorted
  comma-joined strings):
  - `instruments`, key `id`
  - `instrument-groups`, key `groupId`
  - `firms`, key `id`
  - `accounts`, key `id`; closed accounts stay, with `closed = true`
  - `sessions`, key `sessionKey` = `<senderCompId>/<targetCompId>`; removed sessions stay, with
    `removed = true`
  - `config`, key `name`: `type`, `mutability`, `takesEffect`, `requiredRole`, and `value` as a string

- Venue state (T-0190):
  - `instrument-status`, key `instrumentId`: `tradingState`, `subPhase`, `halted`, `suspended`,
    `auction`, `referencePrice`, `referencePriceSource`
  - `kill-switch`, key `blockKey` = `<SCOPE>:<id>` (WebUI reserves the column name `key`): `scope`,
    `targetId`, `confirmed`, `commandSeq`
- Market data (T-0191), conflated to 250 ms per instrument:
  - `book`, key `instrumentId`: `bidLevels`, `askLevels`, and `bid<n>Px` / `bid<n>Qty` /
    `ask<n>Px` / `ask<n>Qty` for levels 1–10 (fixed-point prices ×10 000; 0 past the last level)
  - `trade-stats`, key `instrumentId`: `tradeCount`, `volume`, `vwap`, `lastPx`, `lastQty`

**The venue must publish the admin broadcast** for reference tables to update live: set
`market.admin.broadcast.mode=PRIMARY` and `market.admin.broadcast.log-path` on the admin-active
process (single-JVM Topology B included, T-0189), and point `adminBroadcastDir` at that path.
Without it, mutations reach no queue and the tables only show the cold-start REST snapshot.

Application Definition fragment:

```json
{
  "dataSources": [
    { "id": "venue", "plugin": "soliscode.market-venue", "adapterGroup": "monolith",
      "config": {
        "commandLogDir": "/var/market/commands",
        "eventLogDir": "/var/market/events",
        "adminBroadcastDir": "/var/market/admin-broadcast"
      } }
  ],
  "tables": [
    { "id": "feed-status", "type": "source", "source": "venue", "key": ["feed"],
      "columns": [ { "id": "feed", "type": "string" }, { "id": "eventLogOpen", "type": "bool" },
                   { "id": "eventLogLag", "type": "int64" } ] }
  ]
}
```

Health is `UP` while the feed thread runs and `DOWN` after it stops. A venue queue that does not
exist yet is a normal state shown per source on `feed-status`, not degraded health. Launch the
monolith with the Chronicle JVM flags from section 3.

## 5. Topology B configuration

Plugins are configured per **data source** in the monolith's Application Definition (`dataSources[]`:
`{"id", "plugin", "adapterGroup", "config": {…string values…}}`), and tables bind to a source by id.

### The market admin app definitions (T-0195)

[`webui/market-admin-dev.json`](webui/market-admin-dev.json) and
[`webui/market-admin-prod.json`](webui/market-admin-prod.json) define the admin UI: the same eleven
tables, ten panels and twenty-two commands in both (ADR-037: one set of table specs, two sources). Only
the `venue` data source differs:

| File | `venue` source | Tables |
|------|----------------|--------|
| `market-admin-dev.json` | `soliscode.market-venue` over the venue's queues (no Kafka) | by table id |
| `market-admin-prod.json` | `soliscode.kafka-consumer` | `sourceOptions.topic` = `market.${VENUE_ID}.state.<table>` |

Both are generated by [`webui/generate-definitions.py`](webui/generate-definitions.py): edit the
generator, not the JSON, and rerun it. `AppDefinitionTest` checks both with WebUI's own
`MetadataValidator`, and fails if they differ anywhere but their sources. Both read their settings from the monolith's environment:

| Variable | Used by | Meaning |
|----------|---------|---------|
| `MARKET_ADMIN_URL` | both | the admin-active process's base URL, e.g. `http://localhost:8080` |
| `MARKET_ADMIN_KEY` | both | the `X-Admin-Key` (never in the file) |
| `MARKET_COMMAND_LOG_DIR`, `MARKET_EVENT_LOG_DIR`, `MARKET_ADMIN_BROADCAST_DIR` | dev | the venue's queue directories |
| `KAFKA_BOOTSTRAP_SERVERS`, `VENUE_ID` | prod | the cluster and the venue's topic segment |

Panels: Market Overview (feed health — lag and gap per source — above instrument trading status with
halt / resume / suspend / unsuspend), Instruments, Instrument Groups, Firms (suspend, resume, kill
switch, unblock), Accounts (close, kill switch, unblock), Sessions (remove, kill switch, unblock),
Runtime Config (set, reset), Kill Switches, Order Book, Trade Stats. Every action opens its command's
form with the row's ids filled in; the operator adds the mandatory reason.

**Dual-output equivalence** (ADR-037 Consequences): `TopologyBDualOutputEquivalenceSystemTest`
(market-system-tests, Kafka group) runs one venue scenario through both sources — this plugin, and
the Kafka feed read by the stock `soliscode.kafka-consumer` — and requires every table's rows, as each
plugin hands them to a view, to be identical apart from `ts` (each output's emission time).

The monolith loads one with `--webui.metadata.bundled=file:<path>` (a missing file or a directory
fails startup, naming both the path and the property). `sourceOptions` needs `metadataVersion` 1.18,
so both files declare it. Its `${NAME}` placeholders resolve from the monolith's environment when the
definition activates; an unset variable logs a warning naming the table, key and variable, and
resolves to empty.

**Secrets.** WebUI strips `sourceOptions` from every definition it sends to browsers, but not
`dataSources[].config`: an entitled browser sees the literal `${MARKET_ADMIN_KEY}` placeholder, never
its value, which is expanded server-side. Keep real secrets out of both files; supply them through
the monolith's environment only.

### Admin REST API (commands)

- **Base URL:** the process running the `admin-active` profile, which in Topology B is the primary
  (`topology-b` or `topology-b-primary`; the market-data relays do not serve it). Endpoints live under
  `/admin/**` on that process's HTTP port (8080 unless the venue sets `server.port`).
- **Use the typed endpoints** (ADR-015): JSON bodies with a mandatory `reason` and structured error
  codes. Several legacy `AdminRestController` routes ignore their path variable. Fixing them is T-0193;
  don't expose them before then.

### Credentials

- The admin REST API authenticates with an **`X-Admin-Key`** header, resolved against
  `market.admin.rest.credentials-path` (multi-user YAML) or `market.admin.rest.api-key` +
  `principal-name` + `roles` (single user) on the venue.
- If **neither** is set, the key filter is not registered and `/admin/**` is unauthenticated. That is
  acceptable on a dev host only.
- Keep the key out of the Application Definition and the repository: the definitions read it from
  `${MARKET_ADMIN_KEY}` in the monolith's environment.

### The admin command plugin (`soliscode.market-admin`, T-0195)

An action plugin in the same `-plugin` jar that runs the panels' commands against the **typed admin
REST API** (ADR-037 §5), because the stock `soliscode.rest` cannot send `X-Admin-Key` or build paths
like `/admin/instruments/{id}/halt`. Config: `adminRestBaseUrl` (required), `adminApiKey`,
`httpTimeoutMs` (connect timeout, default 5000).

- Commands (`AdminCommandPlugin.ROUTES`): `market.trading.halt|resume|resume-auction|suspend|unsuspend|trigger-auction` (the matching trading state, via the sequenced symbol-keyed routes; the plugin reads the symbol first), `market.instrument.halt|resume|suspend|unsuspend` (the pre-trade flags),
  `market.firm.suspend|resume`, `market.account.close`, `market.session.remove`,
  `market.config.set|reset`, `market.kill-switch.session|firm|account` and their `.unblock`.
- Every command needs a non-blank `reason`; without one it is rejected on that field and never sent.
- A rejection carries the API's own code (`MISSING_REASON`, `NOT_FOUND`, `TYPE_MISMATCH`, …) and
  message, on the named field where there is one (`reason`, `value`).

### Kafka (production)

`soliscode.kafka-consumer` data-source config:

| Key | Meaning | Default |
|-----|---------|---------|
| `bootstrapServers` | Kafka bootstrap servers (required) | — |
| `groupId` | consumer-group prefix; each subscription gets `<groupId>-<uuid>` so it reads the whole topic | `soliscode-kafka-consumer` |
| `autoOffsetReset` | where a new subscription starts; keep `earliest` so a compacted topic replays current state | `earliest` |

Tables select their topic through `sourceOptions.topic`
(`market.<venue>.state.<entity>`, ADR-037 §3; `market.${VENUE_ID}.state.<table>` in
`market-admin-prod.json`). Changing a table's `sourceOptions` restarts the source and drops its open
subscriptions.

## Browser tests (`e2e/`)

Playwright over the real WebUI shell, in both modes (T-0195):

    mvn -DskipTests -Djacoco.check.skip=true install && mvn -pl admin-ui -P webui-run process-resources
    cd admin-ui/e2e && pnpm install
    pnpm e2e:dev                                    # venue plugin, no Kafka
    ./local-kafka.sh 19092 &                        # embedded KRaft broker (no Kafka install)
    KAFKA_BOOTSTRAP_SERVERS=localhost:19092 pnpm e2e:prod

`stack.sh` starts the venue (single-JVM Topology B on :8080, admin key `e2e-admin-key`, market opened
at startup by `market.trading-scheduler.publish-market-open-on-start`), the event feed (prod), and
the monolith on :8090 with the market definition. The shell is WebUI's `client/apps/demo`.
`webui-shell.sh` builds it from the **released** source of `webui.version`: a detached worktree of tag
`v<version>` at `$WEBUI_SRC` (default `~/.soliscode/webui-src/<version>`), added from `$WEBUI_REPO`
(default `~/dev/soliscode-webui`) if absent, then `pnpm install --frozen-lockfile`. `buf` must be on your
`PATH`. It is never built from whatever a checkout has on it. The specs open every panel, check that each one shows the
venue's current state and follows live changes (order flow over a minimal FIX client, admin
mutations behind the UI), and drive commands from the panels.

## Known gaps

1. **The stock `soliscode.rest` plugin cannot authenticate to the admin API.** It forwards only W3C
   trace headers (no `X-Admin-Key`), and it sends command parameters as a JSON body to a fixed
   `command.<id>.url`, while the typed admin endpoints carry ids in the path
   (e.g. `/admin/instruments/{id}/halt`). **Resolved in the market:** the admin command plugin above.

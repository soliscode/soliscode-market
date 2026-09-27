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

> Status: the venue data-source plugin (`soliscode.market-venue`, T-0198) is here; it serves the
> `feed-status` table today and the per-entity tables as projections #189–#191 land. The panels and
> the command path come in T-0195. The gaps under [Known gaps](#known-gaps) apply to the WebUI
> `0.1.0-SNAPSHOT` framework as of 2026-09-27.

## 1. Install the WebUI framework locally

The framework is not published to any repository yet, so build it from its own checkout
(gitlab.com/soliscode/soliscode-webui) into your local Maven repository:

```bash
# in the soliscode-webui checkout
mvn -P consumer-artifacts install
```

The `consumer-artifacts` profile also attaches the sources and javadoc jars. The SPI's contracts live
in its javadoc, so attach them in your IDE. This build pins the version in the root POM
(`webui.version`, currently `0.1.0-SNAPSHOT`) and the host SPI version in `admin-ui/pom.xml`
(`solis.spi.version`, currently `0.5.0`).

## 2. Build the plugin jar

```bash
mvn -pl admin-ui -am verify
# → admin-ui/target/admin-ui-1.0-SNAPSHOT-plugin.jar
```

`verify` also runs the WebUI SPI conformance kit against the plugin and the packaging IT
(`AdminUiPluginJarIT`). The IT checks the manifest's `SolisCode-SPI-Version` equals
`solis.spi.version`, that no SPI classes (or SLF4J) were shaded in, and then loads the jar through the
host's real `PluginDiscovery`, asserting every plugin's descriptor SPI version equals the manifest's
(the host compares them for **equality**).

## 3. Run the monolith (`webui-run` profile)

```bash
mvn -pl admin-ui -P webui-run process-resources     # copies the monolith jar to admin-ui/target/webui/
mkdir -p /tmp/webui-plugins && cp admin-ui/target/admin-ui-1.0-SNAPSHOT-plugin.jar /tmp/webui-plugins/
WEBUI_PLUGINS_DIR=/tmp/webui-plugins \
  java -jar admin-ui/target/webui/webui-monolith-app.jar \
       --spring.profiles.active=dev --server.port=8090
```

- **`WEBUI_PLUGINS_DIR`** (`webui.plugins.dir`): directory of plugin jars, matched as `*.jar`
  non-recursively and discovered at startup. Put the admin-ui plugin jar here, and for production also
  the stock plugins from your local repository:
  `~/.m2/repository/com/soliscode/webui/webui-plugin-kafka/0.1.0-SNAPSHOT/webui-plugin-kafka-0.1.0-SNAPSHOT-plugin.jar`
  (and `webui-plugin-rest`, likewise).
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

Tables map to entities **by table id** (or a `table.<tableId>` override), not by `sourceOptions`
(see [Known gaps](#known-gaps)). Rows carry their key columns as fields. Entities served today:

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

`instrument-status`, `kill-switch`, `book` and `trade-stats` arrive with #190–#191.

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
How admin-ui ships its Application Definition is decided in T-0195. The monolith currently loads
a bundled one (`webui.metadata.bundled`).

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
- Keep the key out of the Application Definition and the repository. Supply it from the monolith's
  environment to whichever command plugin T-0195 settles on (see [Known gaps](#known-gaps)).

### Kafka (production)

`soliscode.kafka-consumer` data-source config:

| Key | Meaning | Default |
|-----|---------|---------|
| `bootstrapServers` | Kafka bootstrap servers (required) | — |
| `groupId` | consumer-group prefix; each subscription gets `<groupId>-<uuid>` so it reads the whole topic | `soliscode-kafka-consumer` |
| `autoOffsetReset` | where a new subscription starts; keep `earliest` so a compacted topic replays current state | `earliest` |

Tables select their topic through `sourceOptions.topic`
(`market.<venue>.state.<entity>`, ADR-037 §3). See the first known gap below.

## Known gaps

As of WebUI `0.1.0-SNAPSHOT`, 2026-09-27:

1. **Tables cannot carry `sourceOptions` from metadata.** The monolith's `MetadataSourceReconciler`
   builds every `TableSpec` with empty `sourceOptions`, so a metadata table cannot tell
   `soliscode.kafka-consumer` its `topic`, and the plugin refuses the subscription. The production
   path through the monolith needs an upstream WebUI fix (or a workaround) before T-0195 can finish it.
   Plugins written here must select what to serve by `tableId` or data-source `config`, not by
   `sourceOptions`.
2. **The stock `soliscode.rest` plugin cannot authenticate to the admin API.** It forwards only W3C
   trace headers (no `X-Admin-Key`), and it sends command parameters as a JSON body to a fixed
   `command.<id>.url`, while the typed admin endpoints carry ids in the path
   (e.g. `/admin/instruments/{id}/halt`). Expect a small custom command plugin in T-0195.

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

> Status: the module currently holds the packaging only. The venue data-source plugin arrives in
> T-0198; the panels and the command path in T-0195. The gaps listed under
> [Known gaps](#known-gaps) apply to the WebUI `0.1.0-SNAPSHOT` framework as of 2026-09-27.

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

`verify` also runs the packaging IT (`AdminUiPluginJarIT`). It checks that the manifest carries
`SolisCode-SPI-Version` equal to `solis.spi.version` (the host compares it for **equality** with each
plugin's `PluginDescriptor` version) and that no SPI classes were shaded in.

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

## 4. Topology B configuration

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

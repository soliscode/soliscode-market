package com.soliscode.market.adminui;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.VenueFeed;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.VenueProjections;
import com.soliscode.market.eventfeed.checkpoint.NoCheckpointStore;
import com.soliscode.market.eventfeed.reference.AdminRestSnapshotSource;
import com.soliscode.market.eventfeed.reference.AdminSnapshotSource;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.Config;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/// The venue data-source plugin: the WebUI output of the market event feed (ADR-037, amended by
/// T-0196; T-0198). It embeds `market-event-feed-core`, tails a Topology B venue's queues
/// **read-only** from inside the WebUI server, and serves each feed entity as a live table — so
/// the dev monolith has live admin data with **no Kafka installed**.
///
/// **Dev mode only.** The projection work runs in the WebUI JVM on the venue's host, which relaxes
/// ADR-037 rules I-4/I-6/I-7; it is not approved for a production venue host. Production UIs read
/// the `market-event-feed` Kafka topics instead (ADR-037 §2 "Scope by mode").
///
/// **Configuration** (data-source `config`, all strings):
///
/// | Key | Meaning | Default |
/// |-----|---------|---------|
/// | `commandLogDir` | the venue's `market.persistence.command-log-path` | required |
/// | `eventLogDir` | the venue's `market.persistence.event-log-path` (book-changed log below it) | required |
/// | `adminBroadcastDir` | the venue's admin broadcast queue directory | required |
/// | `statusIntervalMs` | how often the `feed-status` table is refreshed | `1000` |
/// | `adminRestBaseUrl` | admin-active base URL for the reference-data resync | none (broadcast only) |
/// | `adminApiKey` | `X-Admin-Key` for the admin REST API | none |
/// | `adminRestTimeoutMs` | per-request timeout of the resync reads | `5000` |
/// | `table.<tableId>` | the feed entity a WebUI table maps to | the table id itself |
///
/// A table is mapped to an entity by its **table id** (or a `table.<tableId>` override), not by
/// `TableSpec.sourceOptions`, which the WebUI monolith does not populate from metadata. Entities:
/// `feed-status` (key `feed`); `instruments`, `instrument-groups`, `firms`, `accounts`, `sessions`,
/// `config` (#189); `instrument-status`, `kill-switch`, `book`, `trade-stats` as #190–#191 land.
///
/// **Lifecycle.** [#start] opens nothing eagerly: the core waits for each venue queue to exist and
/// never creates it (rule I-2). There is no checkpoint; every start is a cold start. The core runs
/// on a dedicated daemon thread; [#stop] ends it, detaches every subscriber, and is idempotent.
///
/// Thread safety: host threads call the SPI methods; the feed thread delivers records.
public final class VenueDataSourcePlugin implements DataSourcePlugin {

    /// The plugin id Application Definitions reference in `dataSources[].plugin`.
    public static final String PLUGIN_ID = "soliscode.market-venue";

    /// The data-source SPI version this plugin is built against. Must equal the jar manifest's
    /// `SolisCode-SPI-Version` (`solis.spi.version` in `admin-ui/pom.xml`): the host compares them
    /// for equality. The packaging IT checks it.
    static final Version SPI_VERSION = Version.of(0, 5, 0);

    /// This plugin's own version.
    static final Version PLUGIN_VERSION = Version.of(1, 0, 0);

    static final String COMMAND_LOG_DIR = "commandLogDir";
    static final String EVENT_LOG_DIR = "eventLogDir";
    static final String ADMIN_BROADCAST_DIR = "adminBroadcastDir";
    static final String STATUS_INTERVAL_MS = "statusIntervalMs";
    static final String TABLE_PREFIX = "table.";
    static final String ADMIN_REST_BASE_URL = "adminRestBaseUrl";
    static final String ADMIN_API_KEY = "adminApiKey";
    static final String ADMIN_REST_TIMEOUT_MS = "adminRestTimeoutMs";

    private static final long DEFAULT_STATUS_INTERVAL_MS = 1_000L;
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);
    private static final long DEFAULT_ADMIN_REST_TIMEOUT_MS = 5_000L;

    private final @Nullable VenueProjections projectionsOverride;
    private final AtomicReference<HealthStatus> health =
            new AtomicReference<>(HealthStatus.down("not started"));

    private @Nullable PluginContext context;
    private @Nullable VenuePaths paths;
    private long statusIntervalMillis = DEFAULT_STATUS_INTERVAL_MS;
    private volatile @Nullable Running running;

    /// Creates the plugin with the production projection set. The host constructs plugins through
    /// this public no-arg constructor.
    public VenueDataSourcePlugin() {
        this.projectionsOverride = null;
    }

    /// Creates the plugin with a specific projection set, for embedding and tests. The host never
    /// uses this constructor; it always constructs through the no-arg one.
    ///
    /// @param projectionsArg the projections to run over the venue sources
    public VenueDataSourcePlugin(final VenueProjections projectionsArg) {
        this.projectionsOverride = projectionsArg;
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, PLUGIN_VERSION, SPI_VERSION,
                Set.of(Capability.SUBSCRIBE, Capability.SNAPSHOT));
    }

    @Override
    public void init(final PluginContext ctx) {
        Config config = ctx.config();
        this.paths = new VenuePaths(requiredPath(config, COMMAND_LOG_DIR), requiredPath(config, EVENT_LOG_DIR),
                requiredPath(config, ADMIN_BROADCAST_DIR));
        long interval = config.getLong(STATUS_INTERVAL_MS, DEFAULT_STATUS_INTERVAL_MS);
        if (interval <= 0) {
            throw new IllegalArgumentException(STATUS_INTERVAL_MS + " must be > 0: " + interval);
        }
        this.statusIntervalMillis = interval;
        this.context = ctx;
    }

    @Override
    public synchronized void start() {
        if (running != null) {
            return;
        }
        PluginContext ctx = requireInitialised();
        VenuePaths venue = requirePaths();
        WebUiFeedSink sink = new WebUiFeedSink(ctx.logger());
        VenueProjections projections = projectionsOverride != null
                ? projectionsOverride
                : VenueProjections.standard(adminSnapshotSource(ctx.config()), System::currentTimeMillis);
        FeedRuntime runtime = VenueFeed.builder(venue, projections)
                .sink(sink)
                .checkpointStore(new NoCheckpointStore())
                .statusIntervalMillis(statusIntervalMillis)
                .build();
        Thread thread = new Thread(() -> runFeed(runtime, ctx.logger()), "venue-feed-" + ctx.sourceId());
        thread.setDaemon(true);
        running = new Running(sink, runtime, thread);
        health.set(HealthStatus.up());
        thread.start();
        ctx.logger().log(Level.INFO, "venue feed started over {0} (dev mode, no checkpoint)", venue);
    }

    @Override
    public synchronized void stop() {
        Running current = running;
        running = null;
        if (current == null) {
            return;
        }
        current.sink.closeAll();
        current.runtime.stop();
        try {
            current.thread.join(STOP_TIMEOUT.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        health.set(HealthStatus.down("stopped"));
    }

    /// Returns `UP` while the feed thread runs and `DOWN` otherwise. A venue queue that does not
    /// exist yet is a normal "waiting for the venue" state, not a fault: it is reported per source
    /// on the `feed-status` table (`<source>Open`), not as degraded health.
    ///
    /// @return the plugin's health
    @Override
    public HealthStatus health() {
        Running current = running;
        if (current != null && !current.thread().isAlive()) {
            return HealthStatus.down("venue feed thread stopped");
        }
        return health.get();
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        return requireRunning().sink.subscribe(entityFor(table), listener);
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        Map<RecordKey, FieldMap> rows = requireRunning().sink.rows(entityFor(table));
        List<Map.Entry<RecordKey, FieldMap>> selected = new ArrayList<>();
        boolean truncated = false;
        for (Map.Entry<RecordKey, FieldMap> row : rows.entrySet()) {
            if (request.filter().isPresent() && !request.filter().get().evaluate(row.getValue())) {
                continue;
            }
            if (selected.size() >= request.maxRows()) {
                truncated = true;
                break;
            }
            selected.add(Map.entry(row.getKey(), row.getValue()));
        }
        return new ListSnapshot(selected, truncated);
    }

    /// Returns the feed entity a WebUI table maps to: `table.<tableId>` if configured, else the table id.
    ///
    /// @param table the table spec
    /// @return the feed entity a WebUI table maps to
    String entityFor(final TableSpec table) {
        PluginContext ctx = requireInitialised();
        return ctx.config().getString(TABLE_PREFIX + table.tableId(), table.tableId());
    }

    private static void runFeed(final FeedRuntime runtime, final Logger logger) {
        try {
            runtime.run();
        } catch (RuntimeException e) {
            logger.log(Level.ERROR, "venue feed stopped with an error", e);
        }
    }

    private static @Nullable AdminSnapshotSource adminSnapshotSource(final Config config) {
        return config.getString(ADMIN_REST_BASE_URL)
                .<AdminSnapshotSource>map(url -> new AdminRestSnapshotSource(url,
                        config.getString(ADMIN_API_KEY).orElse(null),
                        Duration.ofMillis(config.getLong(ADMIN_REST_TIMEOUT_MS, DEFAULT_ADMIN_REST_TIMEOUT_MS))))
                .orElse(null);
    }

    private static Path requiredPath(final Config config, final String key) {
        return Path.of(config.getString(key).orElseThrow(
                () -> new IllegalStateException(PLUGIN_ID + " plugin requires config '" + key + "'")));
    }

    private PluginContext requireInitialised() {
        PluginContext ctx = context;
        if (ctx == null) {
            throw new IllegalStateException(PLUGIN_ID + " plugin is not initialised");
        }
        return ctx;
    }

    private VenuePaths requirePaths() {
        VenuePaths venue = paths;
        if (venue == null) {
            throw new IllegalStateException(PLUGIN_ID + " plugin is not initialised");
        }
        return venue;
    }

    private Running requireRunning() {
        Running current = running;
        if (current == null) {
            throw new IllegalStateException(PLUGIN_ID + " plugin is not running");
        }
        return current;
    }

    /// The running feed: its sink, runtime and thread.
    ///
    /// @param sink the WebUI output
    /// @param runtime the feed runtime
    /// @param thread the feed thread
    private record Running(WebUiFeedSink sink, FeedRuntime runtime, Thread thread) {
    }

    /// A snapshot over an already-copied list of rows.
    private static final class ListSnapshot implements SnapshotResult {

        private final List<Map.Entry<RecordKey, FieldMap>> rows;
        private final boolean truncated;

        ListSnapshot(final List<Map.Entry<RecordKey, FieldMap>> rowsArg, final boolean truncatedArg) {
            this.rows = List.copyOf(rowsArg);
            this.truncated = truncatedArg;
        }

        @Override
        public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
            return rows.iterator();
        }

        @Override
        public boolean truncated() {
            return truncated;
        }

        @Override
        public void close() {
            // nothing to release: rows were copied
        }
    }
}

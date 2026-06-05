package com.soliscode.market.app.config;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Objects;

import javax.sql.DataSource;

import org.agrona.concurrent.UnsafeBuffer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.CommandLogReplayer;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingCommandLogger;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.audit.AuditEventLogWatermark;
import com.soliscode.market.audit.FileAuditEventLogWatermark;
import com.soliscode.market.audit.JdbcAuditEventLogWatermark;
import com.soliscode.market.matching.BookChangedLogWriter;
import com.soliscode.market.matching.EventLogWriter;
import com.soliscode.market.matching.InstrumentRouter;
import com.soliscode.market.matching.MatchingRecoveryCoordinator;
import com.soliscode.market.matching.SnapshotLoader;
import com.soliscode.market.matching.SnapshotWriter;
import com.soliscode.market.matching.WatermarkStore;
import com.soliscode.market.sequencer.SequencerLogReplayer;
import com.soliscode.market.sequencer.SequencerLogWriter;
import com.soliscode.market.session.OrderContextLogWriter;
import com.soliscode.market.session.OrderContextStore;

/// Wires persistence-layer beans active only in Topology B/C
/// (`market.persistence.enabled=true`).
///
/// Provides the event log, snapshot, watermark, command log replay,
/// and recovery coordinator beans needed for durable matching-layer
/// state. Also supplies the `AuditEventLogWatermark` bean used by
/// the audit pipeline.
@Configuration
@Profile({"session-active",
        "sequencer-active", "sequencer-standby",
        "matching-primary", "matching-standby",
        "audit"})
@ConditionalOnProperty(
        name = "market.persistence.enabled", havingValue = "true")
public class PersistenceConfiguration {

    /// Default snapshot buffer capacity: enough for 20 000 orders
    /// and 2 000 stop entries per instrument.
    private static final int DEFAULT_MAX_ORDERS = 20_000;
    private static final int DEFAULT_MAX_STOPS = 2_000;

    /// Creates persistence configuration.
    public PersistenceConfiguration() {}

    /// Topology B/C: durable audit event log watermark backed by a
    /// file or JDBC store. Selects FileAuditEventLogWatermark when
    /// an event-log path is configured, otherwise falls back to
    /// JdbcAuditEventLogWatermark using the application DataSource.
    ///
    /// @param persistence persistence properties
    /// @param dataSource application data source (optional)
    /// @return audit event log watermark
    @Bean
    public AuditEventLogWatermark auditEventLogWatermark(
            final PersistenceProperties persistence,
            final @Autowired(required = false) DataSource dataSource) {
        if (persistence.eventLogPath() != null) {
            return new FileAuditEventLogWatermark(
                    Path.of(persistence.eventLogPath()), 0);
        }
        return new JdbcAuditEventLogWatermark(dataSource, 0);
    }

    /// Creates the event log writer for matching events.
    ///
    /// @param persistence persistence properties
    /// @return event log writer
    @Bean(destroyMethod = "close")
    public EventLogWriter eventLogWriter(final PersistenceProperties persistence) {
        return new EventLogWriter(
                Objects.requireNonNull(persistence.eventLogPath()));
    }

    /// Creates the book-changed log writer. The log directory is
    /// derived as a `book-changed` subdirectory under the event
    /// log path.
    ///
    /// @param persistence persistence properties
    /// @return book-changed log writer
    @Bean(destroyMethod = "close")
    public BookChangedLogWriter bookChangedLogWriter(
            final PersistenceProperties persistence) {
        String dir = Objects.requireNonNull(persistence.eventLogPath())
                + "/book-changed";
        return new BookChangedLogWriter(dir);
    }

    /// Creates the snapshot writer with a pre-allocated buffer.
    ///
    /// @param persistence persistence properties
    /// @return snapshot writer
    @Bean
    public SnapshotWriter snapshotWriter(final PersistenceProperties persistence) {
        int capacity = SnapshotWriter.computeBufferCapacity(
                DEFAULT_MAX_ORDERS, DEFAULT_MAX_STOPS);
        return new SnapshotWriter(
                Path.of(Objects.requireNonNull(persistence.snapshotPath())),
                capacity);
    }

    /// Creates the snapshot loader for recovery.
    ///
    /// @param persistence persistence properties
    /// @return snapshot loader
    @Bean
    public SnapshotLoader snapshotLoader(final PersistenceProperties persistence) {
        return new SnapshotLoader(
                Path.of(Objects.requireNonNull(persistence.snapshotPath())));
    }

    /// Creates the watermark store. The watermark file is stored
    /// under the event log directory as `watermark`.
    ///
    /// @param persistence persistence properties
    /// @return watermark store
    @Bean
    public WatermarkStore watermarkStore(final PersistenceProperties persistence) {
        return new WatermarkStore(
                Path.of(Objects.requireNonNull(persistence.eventLogPath()),
                        "watermark"));
    }

    /// Creates the command log replayer backed by the sequencer
    /// Chronicle Queue log. `SequencerLogReplayer` implements
    /// `CommandLogReplayer` so the matching layer depends only
    /// on the API interface.
    ///
    /// @param persistence persistence properties
    /// @param codec codec for decoding command payloads
    /// @return command log replayer
    @Bean(destroyMethod = "close")
    public CommandLogReplayer commandLogReplayer(
            final PersistenceProperties persistence,
            final Codec<MatchingCommand, MatchingEvent> codec) {
        return new SequencerLogReplayer(
                Objects.requireNonNull(persistence.commandLogPath()), codec);
    }

    /// Creates the matching recovery coordinator. Recovery runs
    /// during bean creation so that it completes before the
    /// matching thread pool starts.
    ///
    /// @param snapshotLoader snapshot loader
    /// @param watermarkStore watermark store
    /// @param commandLogReplayer command log replayer
    /// @param eventLogWriter event log writer
    /// @param instrumentRouter instrument router for replay
    ///     dispatch
    /// @return recovery coordinator (already recovered)
    @Bean
    public MatchingRecoveryCoordinator matchingRecoveryCoordinator(
            final SnapshotLoader snapshotLoader,
            final WatermarkStore watermarkStore,
            final CommandLogReplayer commandLogReplayer,
            final EventLogWriter eventLogWriter,
            final InstrumentRouter instrumentRouter) {
        MatchingRecoveryCoordinator coordinator =
                new MatchingRecoveryCoordinator(
                        snapshotLoader, watermarkStore,
                        commandLogReplayer, eventLogWriter,
                        instrumentRouter);
        coordinator.recover();
        return coordinator;
    }

    /// Creates the command logger that writes each inbound matching command to
    /// the sequencer log before `InstrumentProcessor` executes it.
    ///
    /// Written before execution so that a crash after the log write but before
    /// execution causes the command to be re-applied on recovery (idempotency
    /// guard in `processCommand` prevents double-application on clean restarts).
    ///
    /// @param persistence persistence properties
    /// @param codec codec for encoding commands to bytes
    /// @return command logger
    @Bean(destroyMethod = "close")
    public MatchingCommandLogger matchingCommandLogger(
            final PersistenceProperties persistence,
            final Codec<MatchingCommand, MatchingEvent> codec) {
        String path = Objects.requireNonNull(
                persistence.commandLogPath());
        return new PersistentCommandLogger(path, codec);
    }

    /// Creates the order-context log writer for session-layer crash recovery.
    ///
    /// Attaches the writer to the `OrderContextStore` so that every `put()`,
    /// `remove()`, and `updateClOrdId()` call persists a record. The context
    /// log lives under `{eventLogPath}/session-context`.
    ///
    /// Call `orderContextStore.replay()` before
    /// `EventLogCatchUpReader.catchUp()` to rebuild session state on restart.
    ///
    /// @param persistence persistence properties
    /// @param orderContextStore the store to attach the writer to
    /// @return the order-context log writer
    @Bean(destroyMethod = "close")
    public OrderContextLogWriter orderContextLogWriter(
            final PersistenceProperties persistence,
            final OrderContextStore orderContextStore) {
        String contextLogPath = Objects.requireNonNull(
                persistence.eventLogPath()) + "/session-context";
        OrderContextLogWriter writer = new OrderContextLogWriter(contextLogPath);
        orderContextStore.setLogWriter(writer);
        return writer;
    }

    /// Encodes each `MatchingCommand` to bytes and appends a sequenced frame to
    /// the Chronicle Queue command log. Shared across all matching threads;
    /// `log()` is synchronized to serialize codec use and log writes.
    private static final class PersistentCommandLogger
            implements MatchingCommandLogger, AutoCloseable {

        private static final int ENCODE_BUFFER_SIZE = 4096;

        private final SequencerLogWriter logWriter;
        private final Codec<MatchingCommand, MatchingEvent> codec;
        private final ByteBuffer encodeBuffer =
                ByteBuffer.allocate(ENCODE_BUFFER_SIZE);
        private final UnsafeBuffer agronaBuffer = new UnsafeBuffer();

        PersistentCommandLogger(
                final String commandLogPath,
                final Codec<MatchingCommand, MatchingEvent> codecArg) {
            this.logWriter = new SequencerLogWriter(commandLogPath);
            this.codec = codecArg;
        }

        @Override
        public synchronized void log(final long seqNo, final MatchingCommand command) {
            encodeBuffer.clear();
            int length = codec.encode(command, encodeBuffer, 0);
            agronaBuffer.wrap(encodeBuffer.array(), 0, length);
            logWriter.append(seqNo, agronaBuffer, length);
        }

        @Override
        public void close() {
            logWriter.close();
        }
    }
}

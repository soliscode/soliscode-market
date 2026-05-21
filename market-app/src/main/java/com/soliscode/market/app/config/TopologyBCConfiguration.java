package com.soliscode.market.app.config;

import java.nio.file.Path;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;

import org.jctools.queues.SpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.matching.BookChangedBuffer;
import com.soliscode.market.matching.BookDeltaBufferPool;
import com.soliscode.market.matching.EventLogRelayServer;
import com.soliscode.market.matching.InMemoryLeaseManager;
import com.soliscode.market.matching.MutableBookDelta;
import com.soliscode.market.sequencer.EmbeddedSequencer;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.text.TextCodec;
import com.soliscode.market.transport.inprocess.InProcessTransport;
import com.soliscode.market.transport.inprocess.InProcessTransportMatchingSide;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// Wires transport, codec, and relay beans for Topology B
/// (multi-process local) and Topology C (multi-machine).
///
/// Both topologies use a `Codec` (SBE or Text) for matching
/// command/event serialization. In Topology B the session and matching
/// layers communicate over loopback sockets and share a local
/// filesystem for the event log. In Topology C they communicate over
/// TCP sockets across machines with event log relay for catch-up
/// reads.
///
/// Activated by `@Profile({"topology-b", "topology-c", "topology-b-primary",
/// "topology-c-primary", "restart-test"})` — Feature 026 Phase E2a split-mode
/// primaries need the matching-layer queues, event-log tailer, and lease manager
/// just like the legacy single-context topologies. Split-mode *relay* profiles
/// (`topology-b-relay` / `topology-c-relay`) deliberately do NOT activate this
/// configuration; the relay process runs only market-data-relay beans and never
/// hosts matching/sequencer.
/// `restart-test` activates the same beans for programmatic context-restart
/// tests (see `PersistenceRestartSystemTest`).
@Configuration
@Profile({"topology-b", "topology-c", "topology-b-primary", "topology-c-primary",
        "restart-test", "session-restart-test"})
public class TopologyBCConfiguration {

    private static final Logger log =
            LoggerFactory.getLogger(TopologyBCConfiguration.class);

    /// Creates TopologyBCConfiguration.
    public TopologyBCConfiguration() {}

    /// Codec for matching command/event encoding over socket
    /// transport. Selects SBE (default) or Text based on
    /// `market.codec.type`.
    ///
    /// @param props market properties
    /// @return matching codec
    @Bean
    public Codec<MatchingCommand, MatchingEvent> codec(
            final MarketProperties props) {
        if (props.codec() != null
                && props.codec().type()
                == MarketProperties.CodecConfig.CodecType.TEXT) {
            log.info("Using TextCodec for Topology B/C");
            return new TextCodec();
        }
        log.info("Using SbeCodec for Topology B/C");
        return new SbeCodec();
    }

    /// Matching transport backed by an in-process queue for
    /// Topology B/C. In a single-context Topology B deployment the
    /// matching layer communicates via an in-process MPSC queue
    /// (same as Topology A) while persistence provides durability.
    ///
    /// @param props market properties
    /// @return matching transport
    @Bean
    @Primary
    public Transport<MatchingCommand, MatchingEvent> matchingTransport(
            final MarketProperties props) {
        int capacity = props.transport() != null
                ? props.transport().inboundQueueCapacity() : 4096;
        return new InProcessTransport<>(
                capacity, InProcessTransport.QueueMode.MPSC);
    }

    /// Matching-engine view of the in-process matching transport (T-0091
    /// Phase B-2). See `TopologyAConfiguration.matchingSideTransport` for
    /// rationale.
    @Bean
    public Transport<MatchingCommand, MatchingEvent> matchingSideTransport(
            final Transport<MatchingCommand, MatchingEvent> matchingTransport) {
        InProcessTransport<MatchingCommand, MatchingEvent> ipt =
                (InProcessTransport<MatchingCommand, MatchingEvent>) matchingTransport;
        return new InProcessTransportMatchingSide<>(ipt);
    }

    /// Off-path queue: matching to market data consumer (in-memory
    /// SPSC).
    ///
    /// @param props market properties
    /// @return BookChanged event queue
    @Bean
    public SpscArrayQueue<BookChangedBuffer> bookChangedQueue(
            final MarketProperties props) {
        int capacity = props.transport() != null
                ? props.transport().outboundQueueCapacity() : 4096;
        return new SpscArrayQueue<>(capacity);
    }

    /// Off-path queue: matching to market data consumer for
    /// `BookDelta` events (Feature 026, Rule IMD-02).
    ///
    /// @param props market properties
    /// @return BookDelta event queue
    @Bean
    public SpscArrayQueue<MutableBookDelta> bookDeltaQueue(
            final MarketProperties props) {
        int capacity = props.transport() != null
                ? props.transport().outboundQueueCapacity() : 4096;
        return new SpscArrayQueue<>(capacity);
    }

    /// Per-shard `BookDelta` buffer pool (Feature 026).
    ///
    /// @param props market properties
    /// @return BookDelta buffer pool
    @Bean
    public BookDeltaBufferPool bookDeltaBufferPool(final MarketProperties props) {
        MarketProperties.MarketData md = props.marketData();
        int poolSize = md != null && md.poolSize() > 0 ? md.poolSize() : 256;
        MarketProperties.MarketData.Incremental inc =
                md != null && md.incremental() != null
                    ? md.incremental()
                    : MarketProperties.MarketData.Incremental.disabled();
        boolean orderCountEnabled = md != null && md.fields() != null
                && md.fields().contains(FieldGroup.ORDER_COUNT);
        return new BookDeltaBufferPool(poolSize, inc.maxDeltaEntries(),
                orderCountEnabled);
    }

    /// Off-path queue: matching to audit consumer (in-memory SPSC).
    ///
    /// @param props market properties
    /// @return audit event queue
    @Bean
    public SpscArrayQueue<MatchingEvent> auditQueue(
            final MarketProperties props) {
        int capacity = props.transport() != null
                ? props.transport().outboundQueueCapacity() : 4096;
        return new SpscArrayQueue<>(capacity);
    }

    /// RFQ inbound transport (Topology B/C -- in-process, no RFQ
    /// sequencer).
    ///
    /// @param props market properties
    /// @return RFQ transport
    @Bean
    @ConditionalOnProperty(
            name = "market.rfq.enabled", havingValue = "true")
    public Transport<RfqCommand, RfqEvent> rfqTransport(
            final MarketProperties props) {
        int capacity = props.transport() != null
                ? props.transport().inboundQueueCapacity() : 4096;
        return new InProcessTransport<>(
                capacity, InProcessTransport.QueueMode.MPSC);
    }

    /// Lease manager: in-memory for Topology B (single host).
    /// Topology C would use an etcd-backed lease manager, but the
    /// in-memory fallback is used when `market.lease.type=IN_MEMORY`.
    ///
    /// @return matching lease manager
    @Bean
    public LeaseManager matchingLeaseManager() {
        return new InMemoryLeaseManager();
    }

    /// Creates the RFQ lease manager.
    ///
    /// @return RFQ lease manager
    @Bean
    @ConditionalOnProperty(
            name = "market.rfq.enabled", havingValue = "true")
    public LeaseManager rfqLeaseManager() {
        return new InMemoryLeaseManager();
    }

    /// Creates the market data lease manager.
    ///
    /// @return market data lease manager
    @Bean
    public LeaseManager marketDataLeaseManager() {
        return new InMemoryLeaseManager();
    }

    /// Embedded sequencer counter for Topology B/C.
    ///
    /// @return embedded sequencer
    @Bean
    public EmbeddedSequencer embeddedSequencer() {
        return new EmbeddedSequencer();
    }

    /// Event log tailer supplier for session-layer catch-up reads.
    ///
    /// Opens a Chronicle Queue at `persistence.eventLogPath` and
    /// creates a tailer positioned at the requested index. Used by
    /// `EventLogCatchUpReader` to rebuild session state on startup.
    ///
    /// @param props market properties
    /// @return event log tailer supplier
    @Bean
    @ConditionalOnProperty(
            name = "market.persistence.enabled",
            havingValue = "true")
    public EventLogTailerSupplier eventLogTailerSupplier(
            final MarketProperties props) {
        String eventLogPath = props.persistence().eventLogPath();
        return position -> {
            ChronicleQueue queue = ChronicleQueue.singleBuilder(
                            Path.of(eventLogPath))
                    .rollCycle(LegacyRollCycles.DAILY)
                    .build();
            ExcerptTailer tailer = queue.createTailer();
            if (position > 0) {
                tailer.moveToIndex(position);
            }
            return new ChronicleQueueEventLogTailer(tailer);
        };
    }

    /// Event log relay server for Topology C remote consumers.
    /// Streams event log entries over TCP to session-layer instances
    /// on remote machines.
    ///
    /// Opens its own Chronicle Queue reader at the same event log
    /// path used by `EventLogWriter`.
    ///
    /// @param props market properties
    /// @return event log relay server
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnProperty(
            name = "market.persistence.enabled",
            havingValue = "true")
    public EventLogRelayServer eventLogRelayServer(
            final MarketProperties props) {
        String eventLogPath = props.persistence().eventLogPath();
        ChronicleQueue relayQueue = ChronicleQueue.singleBuilder(
                        Path.of(eventLogPath))
                .rollCycle(LegacyRollCycles.DAILY)
                .readOnly(true)
                .build();
        int relayPort = 0; // bind to a free port
        return new EventLogRelayServer(
                relayPort,
                relayQueue,
                (host, port) -> log.info(
                        "Event log relay published at {}:{}",
                        host, port));
    }

    /// Chronicle Queue adapter implementing `EventLogTailer` for
    /// Topology B local reads. Wraps a Chronicle Queue
    /// `ExcerptTailer` and decodes raw event log entries into
    /// `MatchingEvent` instances.
    ///
    /// Package-private -- only used by the tailer supplier lambda.
    static final class ChronicleQueueEventLogTailer
            implements EventLogTailer {

        private final ExcerptTailer tailer;
        private final MutableMatchingEvent reusableEvent =
                new MutableMatchingEvent();
        private long position;

        ChronicleQueueEventLogTailer(final ExcerptTailer tailerArg) {
            this.tailer = tailerArg;
        }

        @Override
        public @Nullable MatchingEvent poll() {
            try (var dc = tailer.readingDocument()) {
                if (!dc.isPresent() || dc.wire() == null) {
                    return null;
                }
                Bytes<?> bytes =
                        dc.wire().bytes();
                if (bytes.readRemaining() == 0) {
                    return null;
                }
                reusableEvent.reset();
                reusableEvent.eventType(bytes.readInt());
                reusableEvent.orderId(bytes.readLong());
                reusableEvent.execType(bytes.readInt());
                reusableEvent.fillPrice(bytes.readLong());
                reusableEvent.fillQuantity(bytes.readLong());
                reusableEvent.leavesQuantity(bytes.readLong());
                reusableEvent.cumulativeQuantity(
                        bytes.readLong());
                reusableEvent.eventSeqNo(bytes.readLong());
                reusableEvent.receiptTimestampNs(
                        bytes.readLong());
                reusableEvent.executionTimestampNs(
                        bytes.readLong());
                position = dc.index();
                return reusableEvent;
            }
        }

        @Override
        public long currentPosition() {
            return position;
        }
    }
}

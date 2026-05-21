package com.soliscode.market.app.config;

import org.jctools.queues.SpscArrayQueue;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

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
import com.soliscode.market.matching.InMemoryLeaseManager;
import com.soliscode.market.matching.MutableBookDelta;
import com.soliscode.market.sequencer.EmbeddedSequencer;
import com.soliscode.market.transport.inprocess.InProcessTransport;
import com.soliscode.market.transport.inprocess.InProcessTransportMatchingSide;

/// Wires all layers into a single JVM using in-process transports.
///
/// Activated by `@Profile("topology-a")` which corresponds to
/// `market.topology=SINGLE_PROCESS`.
///
/// No [com.soliscode.market.api.Codec] bean is created — `InProcessTransport`
/// passes object references directly without encoding.
@Configuration
@Profile("topology-a")
public class TopologyAConfiguration {

    /// Creates Topology A configuration.
    public TopologyAConfiguration() {}

    /// Inbound transport: session threads to matching thread (MPSC).
    /// No codec needed -- objects passed by reference.
    ///
    /// @param props market properties
    /// @return matching transport
    @Bean
    @Primary
    public Transport<MatchingCommand, MatchingEvent> matchingTransport(final MarketProperties props) {
        int capacity = props.transport() != null ? props.transport().inboundQueueCapacity() : 4096;
        return new InProcessTransport<>(capacity, InProcessTransport.QueueMode.MPSC);
    }

    /// Matching-engine view of the in-process matching transport. T-0091 Phase
    /// B-2 hoisted this bean out of `MatchingConfiguration.instrumentProcessors`
    /// so the matching engine no longer downcasts `Transport` to
    /// `InProcessTransport`; this lets `ChronicleQueueTransportMatchingSide`
    /// be wired in multi-process mode as a drop-in replacement.
    @Bean
    public Transport<MatchingCommand, MatchingEvent> matchingSideTransport(
            final Transport<MatchingCommand, MatchingEvent> matchingTransport) {
        @SuppressWarnings("unchecked")
        InProcessTransport<MatchingCommand, MatchingEvent> ipt =
                (InProcessTransport<MatchingCommand, MatchingEvent>) matchingTransport;
        return new InProcessTransportMatchingSide<>(ipt);
    }

    /// Embedded sequencer counter -- no separate thread, no durable log.
    ///
    /// @return embedded sequencer
    @Bean
    public EmbeddedSequencer embeddedSequencer() {
        return new EmbeddedSequencer();
    }

    /// Off-path queue: matching to market data consumer (in-memory SPSC).
    ///
    /// @param props market properties
    /// @return BookChanged event queue
    @Bean
    public SpscArrayQueue<BookChangedBuffer> bookChangedQueue(final MarketProperties props) {
        int capacity = props.transport() != null ? props.transport().outboundQueueCapacity() : 4096;
        return new SpscArrayQueue<>(capacity);
    }

    /// Off-path queue: matching to market data consumer for `BookDelta` events
    /// (Feature 026, Rule IMD-02). Independent of `bookChangedQueue` so each
    /// event type has its own pool-return backpressure.
    ///
    /// @param props market properties
    /// @return BookDelta event queue
    @Bean
    public SpscArrayQueue<MutableBookDelta> bookDeltaQueue(final MarketProperties props) {
        int capacity = props.transport() != null ? props.transport().outboundQueueCapacity() : 4096;
        return new SpscArrayQueue<>(capacity);
    }

    /// Per-shard `BookDelta` buffer pool (Feature 026). Sized from
    /// `market.market-data.incremental` config; when incremental is disabled, a
    /// minimal pool is created (InstrumentProcessor will not emit deltas unless
    /// `BookDeltaEmission` is wired).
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
    public SpscArrayQueue<MatchingEvent> auditQueue(final MarketProperties props) {
        int capacity = props.transport() != null ? props.transport().outboundQueueCapacity() : 4096;
        return new SpscArrayQueue<>(capacity);
    }

    /// RFQ inbound transport (Topology A -- in-process, no RFQ sequencer).
    ///
    /// @param props market properties
    /// @return RFQ transport
    @Bean
    @ConditionalOnProperty(name = "market.rfq.enabled", havingValue = "true")
    public Transport<RfqCommand, RfqEvent> rfqTransport(final MarketProperties props) {
        int capacity = props.transport() != null ? props.transport().inboundQueueCapacity() : 4096;
        return new InProcessTransport<>(capacity, InProcessTransport.QueueMode.MPSC);
    }

    /// Lease manager: in-memory (single process, always holds lease).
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
    @ConditionalOnProperty(name = "market.rfq.enabled", havingValue = "true")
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
}

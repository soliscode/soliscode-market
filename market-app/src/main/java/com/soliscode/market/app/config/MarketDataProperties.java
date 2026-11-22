/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.marketdata.FieldGroup;

/// `market.market-data.*` configuration tree for market data broadcast
/// (T-0145). Extracted from the former `MarketDataProperties`
/// nested record as part of the per-subsystem properties split.
///
/// @param port TCP port for market data
/// @param depth book depth levels (default 10)
/// @param ioThreads number of IO threads
/// @param poolSize buffer pool size
/// @param queueCapacity outbound queue capacity
/// @param fields enabled field groups
/// @param rfqFillQueueCapacity RFQ fill queue capacity
/// @param sink market data sink settings
/// @param incremental incremental market-data (Feature 026) settings; null = disabled
/// @param maxSubscriptionsPerSession optional cap on concurrent active
///   subscriptions per FIX session (Feature 006 Rule D-20, Feature 026
///   Rule IMD-11); `null` means unlimited
/// @param maxSymbolsPerRequest optional cap on `NoRelatedSym` entries
///   per `MarketDataRequest (35=V)` (Feature 006 Rule D-20, AC-MD-51);
///   `null` means unlimited
/// @param relayChannel relay-channel transport settings (Feature 026
///   Phase E); null disables multi-process relay fan-out
@ConfigurationProperties(prefix = "market.market-data")
public record MarketDataProperties(
        int port,
        Integer depth,
        int ioThreads,
        int poolSize,
        int queueCapacity,
        List<FieldGroup> fields,
        int rfqFillQueueCapacity,
        @Nullable SinkConfig sink,
        @Nullable Incremental incremental,
        @Nullable Integer maxSubscriptionsPerSession,
        @Nullable Integer maxSymbolsPerRequest,
        @Nullable RelayChannel relayChannel
) {
    /// Canonical constructor — Spring Boot's `@ConstructorBinding` is
    /// required because the record declares additional convenience
    /// constructors. Without this annotation Spring's record binding is
    /// ambiguous and silently produces a `null` value when multiple
    /// constructors are present.
    @ConstructorBinding
    public MarketDataProperties {
        if (depth == null) {
            // Default book depth — matches the pre-split consumers'
            // null-block fallback. An explicit `depth: 0` stays 0 so
            // MarketConfigValidator can reject it (T-0145).
            depth = 10;
        }
    }

    /// Legacy convenience constructor (Feature 006, pre-026) — defaults
    /// `incremental` to null (feature disabled), both caps to null
    /// (unlimited), and `relayChannel` to null (relay disabled).
    ///
    /// @param portArg                 market-data port
    /// @param depthArg                book depth
    /// @param ioThreadsArg            I/O thread count
    /// @param poolSizeArg             buffer pool size
    /// @param queueCapacityArg        outbound queue capacity
    /// @param fieldsArg               enabled field groups
    /// @param rfqFillQueueCapacityArg RFQ fill queue capacity
    /// @param sinkArg                 market-data sink settings
    public MarketDataProperties(final int portArg, final int depthArg, final int ioThreadsArg,
                                final int poolSizeArg, final int queueCapacityArg,
                                final List<FieldGroup> fieldsArg,
                                final int rfqFillQueueCapacityArg,
                                final @Nullable SinkConfig sinkArg) {
        this(portArg, depthArg, ioThreadsArg, poolSizeArg, queueCapacityArg, fieldsArg,
             rfqFillQueueCapacityArg, sinkArg, null, null, null, null);
    }

    /// Convenience constructor that accepts incremental config but defaults
    /// both caps and relay channel to null.
    ///
    /// @param portArg                 market-data port
    /// @param depthArg                book depth
    /// @param ioThreadsArg            I/O thread count
    /// @param poolSizeArg             buffer pool size
    /// @param queueCapacityArg        outbound queue capacity
    /// @param fieldsArg               enabled field groups
    /// @param rfqFillQueueCapacityArg RFQ fill queue capacity
    /// @param sinkArg                 market-data sink settings
    /// @param incrementalArg          incremental market-data settings
    public MarketDataProperties(final int portArg, final int depthArg, final int ioThreadsArg,
                                final int poolSizeArg, final int queueCapacityArg,
                                final List<FieldGroup> fieldsArg,
                                final int rfqFillQueueCapacityArg,
                                final @Nullable SinkConfig sinkArg,
                                final @Nullable Incremental incrementalArg) {
        this(portArg, depthArg, ioThreadsArg, poolSizeArg, queueCapacityArg, fieldsArg,
             rfqFillQueueCapacityArg, sinkArg, incrementalArg, null, null, null);
    }

    /// Convenience constructor (incremental + per-session subscription cap)
    /// that defaults `maxSymbolsPerRequest` and `relayChannel` to null.
    ///
    /// @param portArg                        market-data port
    /// @param depthArg                       book depth
    /// @param ioThreadsArg                   I/O thread count
    /// @param poolSizeArg                    buffer pool size
    /// @param queueCapacityArg               outbound queue capacity
    /// @param fieldsArg                      enabled field groups
    /// @param rfqFillQueueCapacityArg        RFQ fill queue capacity
    /// @param sinkArg                        market-data sink settings
    /// @param incrementalArg                 incremental market-data settings
    /// @param maxSubscriptionsPerSessionArg  per-session subscription cap
    public MarketDataProperties(final int portArg, final int depthArg, final int ioThreadsArg,
                                final int poolSizeArg, final int queueCapacityArg,
                                final List<FieldGroup> fieldsArg,
                                final int rfqFillQueueCapacityArg,
                                final @Nullable SinkConfig sinkArg,
                                final @Nullable Incremental incrementalArg,
                                final @Nullable Integer maxSubscriptionsPerSessionArg) {
        this(portArg, depthArg, ioThreadsArg, poolSizeArg, queueCapacityArg, fieldsArg,
             rfqFillQueueCapacityArg, sinkArg, incrementalArg,
             maxSubscriptionsPerSessionArg, null, null);
    }

    /// Convenience constructor (incremental + both caps) that defaults
    /// `relayChannel` to null.
    ///
    /// @param portArg                        market-data port
    /// @param depthArg                       book depth
    /// @param ioThreadsArg                   I/O thread count
    /// @param poolSizeArg                    buffer pool size
    /// @param queueCapacityArg               outbound queue capacity
    /// @param fieldsArg                      enabled field groups
    /// @param rfqFillQueueCapacityArg        RFQ fill queue capacity
    /// @param sinkArg                        market-data sink settings
    /// @param incrementalArg                 incremental market-data settings
    /// @param maxSubscriptionsPerSessionArg  per-session subscription cap
    /// @param maxSymbolsPerRequestArg        per-request symbol cap
    public MarketDataProperties(final int portArg, final int depthArg, final int ioThreadsArg,
                                final int poolSizeArg, final int queueCapacityArg,
                                final List<FieldGroup> fieldsArg,
                                final int rfqFillQueueCapacityArg,
                                final @Nullable SinkConfig sinkArg,
                                final @Nullable Incremental incrementalArg,
                                final @Nullable Integer maxSubscriptionsPerSessionArg,
                                final @Nullable Integer maxSymbolsPerRequestArg) {
        this(portArg, depthArg, ioThreadsArg, poolSizeArg, queueCapacityArg, fieldsArg,
             rfqFillQueueCapacityArg, sinkArg, incrementalArg,
             maxSubscriptionsPerSessionArg, maxSymbolsPerRequestArg, null);
    }

    /// Market data sink configuration.
    ///
    /// @param enabled whether sink is enabled
    /// @param type sink type identifier
    /// @param batchSize flush batch size
    /// @param flushIntervalMs flush interval in milliseconds
    /// @param queueCapacity sink queue capacity
    public record SinkConfig(
            boolean enabled,
            String type,
            int batchSize,
            int flushIntervalMs,
            int queueCapacity
    ) {}

    /// Incremental market-data feed (Feature 026) settings.
    ///
    /// A setting left out takes its default whether or not the block's other settings are given
    /// (T-0280).
    ///
    /// @param enabled whether the incremental feed is active
    /// @param maxDeltaEntries maximum per-level entries per `BookDelta`; 0 or less means the
    ///                        default, 32
    /// @param deltaBufferSize pre-allocated per-buffer size (0 = compute from `maxDeltaEntries`)
    /// @param relayDeltaQueueCapacity relay channel delta queue capacity (per relay process); 0 or
    ///                                less means the default, 64
    public record Incremental(
            boolean enabled,
            int maxDeltaEntries,
            int deltaBufferSize,
            int relayDeltaQueueCapacity
    ) {
        /// The default of `max-delta-entries`.
        public static final int DEFAULT_MAX_DELTA_ENTRIES = 32;
        /// The default of `relay-delta-queue-capacity`.
        public static final int DEFAULT_RELAY_DELTA_QUEUE_CAPACITY = 64;

        /// Applies the defaults.
        public Incremental {
            maxDeltaEntries = maxDeltaEntries > 0 ? maxDeltaEntries : DEFAULT_MAX_DELTA_ENTRIES;
            relayDeltaQueueCapacity = relayDeltaQueueCapacity > 0
                    ? relayDeltaQueueCapacity : DEFAULT_RELAY_DELTA_QUEUE_CAPACITY;
        }

        /// Returns a disabled configuration with the defaults: the block's settings when it is
        /// left out.
        ///
        /// @return a disabled `Incremental` config
        public static Incremental disabled() {
            return new Incremental(false, DEFAULT_MAX_DELTA_ENTRIES, 0, DEFAULT_RELAY_DELTA_QUEUE_CAPACITY);
        }
    }

    /// Relay-channel transport settings (Feature 026 Phase E). Selects the
    /// physical `RelayChannel` implementation between the primary and
    /// relay market-data processes and supplies implementation-specific
    /// parameters. `NONE` disables multi-process relay fan-out; the
    /// primary process publishes nothing on a relay channel and no relay
    /// process is expected. `CHRONICLE` uses `SingleChronicleQueue` for
    /// co-located primary/relay (Topology B). `AERON` uses Aeron MDC over
    /// the same `MediaDriver` as the matching→market-data BookChanged
    /// stream (Topology C).
    ///
    /// @param mode channel implementation selector
    /// @param chronicle Chronicle-Queue specific settings (required when `mode=CHRONICLE`)
    /// @param aeron Aeron MDC specific settings (required when `mode=AERON`)
    public record RelayChannel(
            Mode mode,
            @Nullable Chronicle chronicle,
            @Nullable Aeron aeron
    ) {
        /// `RelayChannel` implementation selector.
        public enum Mode {
            /// No relay channel — primary publishes nothing; no relay process.
            NONE,
            /// Chronicle Queue single-file writer/tailer (Topology B).
            CHRONICLE,
            /// Aeron MDC publication/subscription (Topology C).
            AERON
        }

        /// Returns a disabled relay-channel configuration.
        ///
        /// @return a `NONE`-mode config with empty sub-records
        public static RelayChannel disabled() {
            return new RelayChannel(Mode.NONE, null, null);
        }

        /// Chronicle-Queue specific settings.
        ///
        /// @param path filesystem path to the queue directory — created if
        ///     absent; shared between the primary writer and all relay
        ///     tailers
        /// @param rollCycle roll cycle name (e.g. `DAILY`, `HOURLY`,
        ///     `MINUTELY`); must match one of
        ///     `net.openhft.chronicle.queue.rollcycles.LegacyRollCycles`
        /// @param sourceId source identifier baked into the queue for
        ///     multi-writer detection; typical values are small positive
        ///     ints
        public record Chronicle(
                String path,
                String rollCycle,
                int sourceId
        ) {}

        /// Aeron MDC specific settings.
        ///
        /// @param channel Aeron channel URI (e.g.
        ///     `aeron:udp?endpoint=primary-host:40456|control=primary-host:40457|control-mode=dynamic`
        ///     for MDC, or `aeron:ipc` for co-located)
        /// @param streamId Aeron stream identifier — distinct from the
        ///     BookChanged stream ID on the same MediaDriver
        /// @param mediaDriverDir optional path to the Aeron media driver
        ///     directory; when `null` the Aeron default directory is used.
        ///     Set in test harnesses that launch an embedded
        ///     `MediaDriver` and pass the directory via CLI arg.
        /// @param driverTimeoutMs Aeron client driver-liveness timeout in
        ///     milliseconds; {@code 0} uses `market.artio.driver-timeout-seconds`
        ///     (default 60 s).
        ///     Increase in test harnesses where context initialization
        ///     takes longer than the default timeout.
        /// @param archive optional Aeron Archive settings; when present the
        ///     primary records its publication and relay late-joiners replay
        ///     missed frames before subscribing to the live stream.
        public record Aeron(
                String channel,
                int streamId,
                @Nullable String mediaDriverDir,
                long driverTimeoutMs,
                @Nullable ArchiveSettings archive
        ) {}

        /// Aeron Archive connection settings used by both the primary
        /// (to start recording) and the relay (to replay missed frames).
        ///
        /// @param controlChannel archive control-request channel URI
        ///     (e.g. `aeron:ipc` for co-located, UDP for multi-process)
        /// @param controlStreamId archive control-request stream identifier
        /// @param replayChannel channel URI the archive sends replayed
        ///     frames to; must be reachable from the relay process
        /// @param replayStreamId stream identifier for replayed frames
        public record ArchiveSettings(
                String controlChannel,
                int controlStreamId,
                String replayChannel,
                int replayStreamId
        ) {}
    }
}

/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.util.unit.DataSize;

import com.soliscode.market.session.fixp.FixpSettings;

/// `market.order-entry.fixp.*`: the binary order-entry (FIXP 1.1 with SBE) acceptor's venue-wide
/// settings (T-0439, Feature 042; the tech design's "Settings" table). A key left out takes its
/// default.
///
/// @param enabled whether the acceptor runs (FXS-1); default `false`
/// @param port the binary order-entry port; default 9880, `0` binds a free one. Start-up is refused
///        when it equals another port the process binds (SET-1)
/// @param bindHost the address it listens on; default `0.0.0.0`
/// @param maxFrameBytes the longest frame taken, SOFH included, 512 to 65,535; default 4096
/// @param keepalive the keepalive intervals an Establish may ask for (FXS-6)
/// @param negotiateTimeout how long a connection may go without a Negotiate or Establish; default 5s
/// @param establishTimeout how long a negotiated connection may go without an Establish; default 5s
/// @param timestampSkew how far a Negotiate's or Establish's timestamp may be from the venue clock;
///        default 30s
/// @param retransmit the retransmission limit (RTX-3)
/// @param retention how much each FIXP session keeps for retransmission (RTX-1)
/// @param slowConsumer when a connection that does not read is ended
/// @param readsPerPoll the most frames read per connection per duty cycle; default 16
@ConfigurationProperties(prefix = "market.order-entry.fixp")
public record FixpProperties(
        boolean enabled,
        @Nullable Integer port,
        @Nullable String bindHost,
        @Nullable Integer maxFrameBytes,
        @Nullable Keepalive keepalive,
        @Nullable Duration negotiateTimeout,
        @Nullable Duration establishTimeout,
        @Nullable Duration timestampSkew,
        @Nullable Retransmit retransmit,
        @Nullable Retention retention,
        @Nullable SlowConsumer slowConsumer,
        @Nullable Integer readsPerPoll) {

    /// The binary order-entry port's default.
    public static final int DEFAULT_PORT = 9880;

    /// Canonical constructor: `@ConstructorBinding` because the record has a convenience constructor.
    @ConstructorBinding
    public FixpProperties { }

    /// The acceptor off, every other setting at its default.
    public FixpProperties() {
        this(false, null, null, null, null, null, null, null, null, null, null, null);
    }

    /// The port, 9880 when not given.
    ///
    /// @return the port
    public int portOrDefault() {
        return port != null ? port : DEFAULT_PORT;
    }

    /// The listening address, `0.0.0.0` when not given.
    ///
    /// @return the address
    public String bindHostOrDefault() {
        return bindHost != null && !bindHost.isBlank() ? bindHost : "0.0.0.0";
    }

    /// The retention, its defaults when not given.
    ///
    /// @return the retention
    public Retention retentionOrDefault() {
        return retention != null ? retention : new Retention(null, null, null);
    }

    /// The acceptor's settings, each one given or its default.
    ///
    /// @return the settings
    /// @throws IllegalArgumentException if one is out of its range
    public FixpSettings settings() {
        FixpSettings defaults = FixpSettings.defaults();
        Keepalive k = keepalive != null ? keepalive : new Keepalive(null, null);
        SlowConsumer slow = slowConsumer != null ? slowConsumer : new SlowConsumer(null, null);
        return new FixpSettings(
                maxFrameBytes != null ? maxFrameBytes : defaults.maxFrameBytes(),
                k.min() != null ? k.min() : defaults.keepaliveMin(),
                k.max() != null ? k.max() : defaults.keepaliveMax(),
                negotiateTimeout != null ? negotiateTimeout : defaults.negotiateTimeout(),
                establishTimeout != null ? establishTimeout : defaults.establishTimeout(),
                timestampSkew != null ? timestampSkew : defaults.timestampSkew(),
                retransmit != null && retransmit.maxCount() != null
                        ? retransmit.maxCount() : defaults.retransmitMaxCount(),
                slow.maxBufferBytes() != null ? slow.maxBufferBytes().toBytes() : defaults.slowConsumerMaxBytes(),
                slow.timeout() != null ? slow.timeout() : defaults.slowConsumerTimeout(),
                readsPerPoll != null ? readsPerPoll : defaults.readsPerPoll());
    }

    /// `keepalive.*`: the bounds of the keepalive interval an Establish may ask for (FXS-6).
    ///
    /// @param min the shortest; default 100ms
    /// @param max the longest; default 60s
    public record Keepalive(@Nullable Duration min, @Nullable Duration max) { }

    /// `retransmit.*`.
    ///
    /// @param maxCount the most messages one RetransmitRequest may ask for (RTX-3); default 5000
    public record Retransmit(@Nullable Integer maxCount) { }

    /// `retention.*`: what each FIXP session keeps for retransmission (RTX-1), the oldest evicted
    /// first.
    ///
    /// @param maxMessages the most messages; default 1,000,000
    /// @param maxBytes the most bytes of the mapped store (Topologies B and C); default 256MB
    /// @param memoryMaxBytes the most bytes of the in-memory store (Topology A); default 16MB, the
    ///        index (8 bytes per message kept) on top
    public record Retention(@Nullable Long maxMessages, @Nullable DataSize maxBytes,
            @Nullable DataSize memoryMaxBytes) {

        /// The default of `max-messages`.
        public static final long DEFAULT_MAX_MESSAGES = 1_000_000L;
        /// The default of `max-bytes`.
        public static final DataSize DEFAULT_MAX_BYTES = DataSize.ofMegabytes(256);
        /// The default of `memory-max-bytes`.
        public static final DataSize DEFAULT_MEMORY_MAX_BYTES = DataSize.ofMegabytes(16);

        /// The most messages, the default when not given.
        ///
        /// @return the count
        public long maxMessagesOrDefault() {
            return maxMessages != null ? maxMessages : DEFAULT_MAX_MESSAGES;
        }

        /// The most bytes of a mapped store, the default when not given.
        ///
        /// @return the bytes
        public long maxBytesOrDefault() {
            return (maxBytes != null ? maxBytes : DEFAULT_MAX_BYTES).toBytes();
        }

        /// The most bytes of an in-memory store, the default when not given.
        ///
        /// @return the bytes
        public long memoryMaxBytesOrDefault() {
            return (memoryMaxBytes != null ? memoryMaxBytes : DEFAULT_MEMORY_MAX_BYTES).toBytes();
        }
    }

    /// `slow-consumer.*`: a connection whose backlog (stored, not written) stays over
    /// `max-buffer-bytes` for `timeout` is ended, as `market.artio.engine.slow-consumer.*` for FIX.
    ///
    /// @param maxBufferBytes the backlog; default 4MB
    /// @param timeout how long; default 30s
    public record SlowConsumer(@Nullable DataSize maxBufferBytes, @Nullable Duration timeout) { }
}

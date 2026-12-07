/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingEventCodec;

/// Relay-tier frame consumer for the T-0110 plugin-SPI relay pipeline.
///
/// Owned by the standby's relay-drain thread. For every inbound
/// `MATCHING_EVENT (0x07)` frame it decodes the body via
/// `MatchingEventCodec` and forwards the event to the local
/// `MatchingEventBroker`, which fans to the standby's listener set
/// (`DepthCacheUpdater` + `MdFixAcceptorBridge`).
///
/// Unknown frame types are logged at WARN and dropped — there is no
/// fallback to the legacy F-026 `SNAPSHOT` / `EMPTY_SNAPSHOT` / `DELTA`
/// frame handling, which was removed wholesale in T-0110.
///
/// **Thread safety.** Intended to be called from a single relay-side
/// poll thread driving `RelayChannel.pollFrame`. The broker handles all
/// cross-thread visibility internally.
public final class RelayMatchingEventConsumer {

    private static final Logger LOG =
            LoggerFactory.getLogger(RelayMatchingEventConsumer.class);

    private final MatchingEventBroker broker;
    private final MatchingEventCodec codec;

    /// Feature 032 / legacy: optional flag set to `true` once the first
    /// `MATCHING_EVENT` frame is decoded — the standby treats first event
    /// arrival as "relay primed and ready". Null when readiness tracking
    /// is not wired (Topology A in-process, unit tests).
    private final @Nullable AtomicBoolean relayReady;

    /// Creates a relay-tier consumer over an event broker.
    ///
    /// @param brokerArg the matching-event broker to fan decoded events through
    /// @param codecArg  reusable codec that wraps the inbound buffer in a flyweight
    public RelayMatchingEventConsumer(final MatchingEventBroker brokerArg,
                                      final MatchingEventCodec codecArg) {
        this(brokerArg, codecArg, null);
    }

    /// Creates a relay-tier consumer with a readiness flag. The flag flips
    /// to `true` on the first successfully-decoded `MATCHING_EVENT` so
    /// `RelayReadinessIndicator` can report UP to the actuator endpoint.
    ///
    /// @param brokerArg      the matching-event broker
    /// @param codecArg       reusable codec
    /// @param relayReadyArg  readiness flag set to true on first event;
    ///                       null to skip readiness tracking
    public RelayMatchingEventConsumer(final MatchingEventBroker brokerArg,
                                      final MatchingEventCodec codecArg,
                                      final @Nullable AtomicBoolean relayReadyArg) {
        this.broker = Objects.requireNonNull(brokerArg, "broker");
        this.codec = Objects.requireNonNull(codecArg, "codec");
        this.relayReady = relayReadyArg;
    }

    /// Frame-type-aware entry point invoked by the relay's poll loop —
    /// `relayChannel.pollFrame(consumer::onFrame)`. Routes by
    /// `RelayFrameType`:
    ///
    ///   - `MATCHING_EVENT (0x07)` → `MatchingEventCodec.decode(...)` →
    ///     `MatchingEventBroker.on*`.
    ///
    /// Any other frame-type byte is logged at WARN and dropped — there is
    /// no longer any per-frame fallback for the legacy F-026 substrate
    /// frame types.
    ///
    /// @param frameType    the frame-type discriminator byte
    /// @param instrumentId the instrument identity carried in the header
    ///                     (unused by `MATCHING_EVENT` decode; the body's
    ///                     decoded fields are authoritative — kept on the
    ///                     signature so this method matches `RelayFrameHandler`)
    /// @param seq          the frame's sequence number (header-carried;
    ///                     also embedded in the body)
    /// @param body         the frame body bytes
    /// @param offset       start offset within `body`
    /// @param length       number of valid body bytes
    public void onFrame(final byte frameType, final int instrumentId, final long seq,
                        final byte[] body, final int offset, final int length) {
        if (frameType == RelayFrameType.MATCHING_EVENT.value()) {
            try {
                codec.decode(body, offset, length, broker.asListener());
                final AtomicBoolean ready = relayReady;
                if (ready != null) {
                    ready.set(true);
                }
            } catch (final RuntimeException ex) {
                LOG.warn("RelayMatchingEventConsumer: failed to decode MATCHING_EVENT "
                        + "frame for instrument {} seq {}: {}",
                        instrumentId, seq, ex.getMessage(), ex);
            }
        } else {
            LOG.warn("RelayMatchingEventConsumer received unknown frame type {} "
                    + "for instrument {}", frameType, instrumentId);
        }
    }
}

/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.MutableDirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import io.aeron.ExclusivePublication;
import io.aeron.Publication;

/// Aeron-backed {@link MdSbeChannelBinding}. Wraps **one or more**
/// {@link ExclusivePublication}s and forwards each `publish()` call to
/// `Publication.offer(buffer, offset, length)` on each.
///
/// **A/B feeds (Rule AB-1 / AB-3).** F-037 Phase 2 (T-0099) ships A/B
/// multicast pairs — each logical channel emits on two independent
/// multicast groups so subscribers can arbitrate on first-arrival to
/// hide single-NIC / single-switch loss. The binding holds N publications
/// (1 in Phase 1; 2 with A/B; possibly more for future fan-out shapes).
/// Per-event flow:
///
///   - Plugin calls `nextSeqNum()` once → single seqNum used for the event.
///   - Plugin encodes the event with that seqNum into its pre-allocated
///     buffer (one encode).
///   - Plugin calls `publish(buffer, offset, length)`.
///   - Binding iterates its publications and calls `offer(buffer, …)` on
///     each. Aeron's `offer` copies the bytes into the log buffer, so
///     publishing the same buffer to N publications is safe (no double-
///     free / aliasing concerns).
///
/// This satisfies Rule AB-3 (single encode, dual publish) and Rule AB-1
/// (A and B carry identical seqNums — the binding's counter is consulted
/// exactly once by the plugin per event).
///
/// **`ExclusivePublication`** is used (rather than the shared `Publication`)
/// so the matching dispatch thread has exclusive ownership of each
/// publication — no contention with other publisher threads.
///
/// **Back-pressure handling (Rule XPT-2).** When `offer()` returns a
/// negative sentinel (`BACK_PRESSURED`, `NOT_CONNECTED`, `ADMIN_ACTION`,
/// `CLOSED`, or `MAX_POSITION_EXCEEDED`), the binding increments a
/// per-publication counter, logs at INFO (CLOSED logs at WARN once) and
/// continues to the next publication. The matching thread MUST NOT
/// block; subscribers recover via the snapshot + retransmission path.
/// Failure of one publication does NOT short-circuit the others —
/// publishing to B succeeds even if A is back-pressured.
public final class AeronChannelBinding implements MdSbeChannelBinding {

    private static final Logger LOG = LoggerFactory.getLogger(AeronChannelBinding.class);

    private final String channelName;
    private final MdSbeTransportKind kind;
    private final List<ExclusivePublication> publications;
    private final AtomicLong seq = new AtomicLong(0);
    private final long[] backPressureCounts;
    private final long[] notConnectedCounts;
    private final long[] adminActionCounts;
    private final long[] closedCounts;

    /// Creates a binding around a single publication. Convenience for
    /// the Phase 1 single-publication case + test scaffolding.
    ///
    /// @param channelNameArg logical channel name (e.g., "live")
    /// @param kindArg transport kind (typically AERON_MULTICAST; IPC for tests)
    /// @param publicationArg the Aeron publication this binding writes to
    public AeronChannelBinding(final String channelNameArg,
                                final MdSbeTransportKind kindArg,
                                final ExclusivePublication publicationArg) {
        this(channelNameArg, kindArg, List.of(publicationArg));
    }

    /// Creates a binding around two publications (the A/B case). Phase 2
    /// (T-0099) convenience.
    ///
    /// @param channelNameArg logical channel name (e.g., "live")
    /// @param kindArg transport kind (typically AERON_MULTICAST)
    /// @param publicationA the A-stream publication
    /// @param publicationB the B-stream publication
    public AeronChannelBinding(final String channelNameArg,
                                final MdSbeTransportKind kindArg,
                                final ExclusivePublication publicationA,
                                final ExclusivePublication publicationB) {
        this(channelNameArg, kindArg, List.of(publicationA, publicationB));
    }

    /// Creates a binding around N publications. Any failure of one
    /// publication during `publish` is non-fatal — the remaining
    /// publications still receive the message.
    ///
    /// @param channelNameArg logical channel name
    /// @param kindArg transport kind
    /// @param publicationsArg the publications to publish on (must be non-empty)
    public AeronChannelBinding(final String channelNameArg,
                                final MdSbeTransportKind kindArg,
                                final List<ExclusivePublication> publicationsArg) {
        if (publicationsArg.isEmpty()) {
            throw new IllegalArgumentException(
                    "AeronChannelBinding requires at least one publication");
        }
        this.channelName = channelNameArg;
        this.kind = kindArg;
        this.publications = new ArrayList<>(publicationsArg);
        int n = publications.size();
        this.backPressureCounts = new long[n];
        this.notConnectedCounts = new long[n];
        this.adminActionCounts = new long[n];
        this.closedCounts = new long[n];
    }

    @Override
    public String channelName() {
        return channelName;
    }

    @Override
    public MdSbeTransportKind kind() {
        return kind;
    }

    @Override
    public List<String> endpoints() {
        List<String> endpoints = new ArrayList<>(publications.size());
        for (final ExclusivePublication publication : publications) {
            endpoints.add(publication.channel() + ";stream=" + publication.streamId());
        }
        return endpoints;
    }

    /// The transport kind of an Aeron channel URI (T-0232): `aeron:ipc` is [MdSbeTransportKind#AERON_IPC],
    /// anything else (UDP) is [MdSbeTransportKind#AERON_MULTICAST].
    ///
    /// @param channel the Aeron channel URI
    /// @return its transport kind
    public static MdSbeTransportKind kindOf(final String channel) {
        return channel.startsWith("aeron:ipc") ? MdSbeTransportKind.AERON_IPC : MdSbeTransportKind.AERON_MULTICAST;
    }

    @Override
    public long nextSeqNum() {
        return seq.incrementAndGet();
    }

    @Override
    public void publish(final MutableDirectBuffer buffer, final int offset, final int length) {
        // Iterate by index (avoids iterator allocation on the hot path).
        for (int i = 0; i < publications.size(); i++) {
            ExclusivePublication pub = publications.get(i);
            long result = pub.offer(buffer, offset, length);
            if (result >= 0) {
                continue;
            }
            // Per-publication back-pressure handling. Per Rule XPT-2 the
            // matching thread continues regardless; subscribers on the
            // failing publication recover via snapshot/retransmission.
            // CLOSED is the only outcome that gets a WARN log — the
            // others can fire on a slow consumer and would flood the log.
            if (result == Publication.BACK_PRESSURED) {
                backPressureCounts[i]++;
            } else if (result == Publication.NOT_CONNECTED) {
                notConnectedCounts[i]++;
            } else if (result == Publication.ADMIN_ACTION) {
                adminActionCounts[i]++;
            } else if (result == Publication.CLOSED) {
                closedCounts[i]++;
                LOG.warn("Aeron publication CLOSED on channel={} pubIndex={} "
                        + "— no further events will be published on this "
                        + "publication until restart", channelName, i);
            }
            // MAX_POSITION_EXCEEDED is a publication-rotation event —
            // Aeron recovers automatically; no per-event log needed.
        }
    }

    /// Closes all underlying Aeron publications. Called by Spring's
    /// `destroyMethod` plumbing on context shutdown.
    public void close() {
        for (final ExclusivePublication pub : publications) {
            try {
                pub.close();
            } catch (final RuntimeException e) {
                LOG.warn("Failed to close publication on channel={}: {}",
                        channelName, e.toString());
            }
        }
    }

    /// Number of publications this binding writes to (1 in Phase 1
    /// single-publication mode; 2 with A/B; possibly more for future
    /// fan-out shapes).
    ///
    /// @return publication count
    public int publicationCount() {
        return publications.size();
    }

    /// Returns the count of `BACK_PRESSURED` outcomes since binding
    /// creation, summed across all publications. Test + metrics
    /// visibility.
    ///
    /// @return total `BACK_PRESSURED` count across all publications
    public long backPressureCount() {
        return Arrays.stream(backPressureCounts).sum();
    }

    /// Returns the count of `BACK_PRESSURED` outcomes for a specific
    /// publication index (0-based).
    ///
    /// @param pubIndex 0-based publication index
    /// @return per-publication count
    public long backPressureCount(final int pubIndex) {
        return backPressureCounts[pubIndex];
    }

    /// Returns the count of `NOT_CONNECTED` outcomes summed across
    /// publications.
    ///
    /// @return total `NOT_CONNECTED` count across all publications
    public long notConnectedCount() {
        return Arrays.stream(notConnectedCounts).sum();
    }

    /// Returns the count of `NOT_CONNECTED` outcomes for a specific
    /// publication index.
    ///
    /// @param pubIndex 0-based publication index
    /// @return per-publication `NOT_CONNECTED` count
    public long notConnectedCount(final int pubIndex) {
        return notConnectedCounts[pubIndex];
    }

    /// Returns the count of `ADMIN_ACTION` outcomes summed across
    /// publications.
    ///
    /// @return total `ADMIN_ACTION` count across all publications
    public long adminActionCount() {
        return Arrays.stream(adminActionCounts).sum();
    }

    /// Returns the count of `ADMIN_ACTION` outcomes for a specific
    /// publication index.
    ///
    /// @param pubIndex 0-based publication index
    /// @return per-publication `ADMIN_ACTION` count
    public long adminActionCount(final int pubIndex) {
        return adminActionCounts[pubIndex];
    }

    /// Returns the count of `CLOSED` outcomes summed across publications.
    ///
    /// @return total `CLOSED` count across all publications
    public long closedCount() {
        return Arrays.stream(closedCounts).sum();
    }

    /// Returns the count of `CLOSED` outcomes for a specific
    /// publication index.
    ///
    /// @param pubIndex 0-based publication index
    /// @return per-publication `CLOSED` count
    public long closedCount(final int pubIndex) {
        return closedCounts[pubIndex];
    }
}

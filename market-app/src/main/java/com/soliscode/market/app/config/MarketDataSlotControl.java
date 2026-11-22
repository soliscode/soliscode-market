/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.marketdata.sbe.ClusterLineChannelBinding;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.session.Session;

/// T-0266 — what a market-data process of a scaled-out layer does with the slot it holds
/// ([MarketDataSlots]):
///
/// - **FIX.** Its acceptor is bound while it holds a slot, and unbound, with its sessions
///   disconnected, when it holds none (a spare). It accepts a Logon only from a participant
///   assigned to its slot ([MarketDataSlotAssignments]).
/// - **SBE.** The holder of slot 0 publishes the feed's line A, of slot 1 line B
///   ([ClusterLineChannelBinding]); any other slot publishes no line.
/// - **Sessions.** At a participant's Logon, a session recorded by another process
///   ([MdSessionStates]) is resumed: the inbound sequence number continues from the recorded one,
///   the outbound one from the recorded checkpoint plus [#outboundMargin] (above anything the old
///   process sent after its last checkpoint; the client's resend request for the difference is
///   answered with a gap fill), and the recorded requests are made again when the session starts.
///   A Logon with `ResetSeqNumFlag=Y`, or one to the process that already holds the session's
///   numbers, starts the session afresh and drops what was recorded.
///
/// Binding and unbinding wait for the engine, so they run on a thread of their own.
public final class MarketDataSlotControl implements MdLogonAuthenticationStrategy.LogonGate, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataSlotControl.class);
    private static final long ENGINE_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);

    private final FixEngine engine;
    private final @Nullable ClusterLineChannelBinding lines;
    private final MarketDataSlotAssignments assignments;
    private final MdSessionStates states;
    private final int outboundMargin;
    private final long engineTimeoutNs;
    private final Map<String, Boolean> resets = new ConcurrentHashMap<>();
    private final ExecutorService binder = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "md-slot-binder");
        t.setDaemon(true);
        return t;
    });
    private volatile int slot = -1;
    private volatile boolean bound;

    /// Creates the control; it holds no slot until [#onSlot].
    ///
    /// @param engineArg the market-data FIX engine (launched unbound)
    /// @param linesArg the SBE feed's live channel, or `null` without the SBE feed
    /// @param assignmentsArg each participant's slot
    /// @param statesArg the participants' recorded sessions
    /// @param outboundMarginArg how far above the recorded checkpoint a resumed session's outbound
    ///        sequence numbers start
    public MarketDataSlotControl(final FixEngine engineArg, final @Nullable ClusterLineChannelBinding linesArg,
            final MarketDataSlotAssignments assignmentsArg, final MdSessionStates statesArg,
            final int outboundMarginArg) {
        this(engineArg, linesArg, assignmentsArg, statesArg, outboundMarginArg, ENGINE_TIMEOUT_NS);
    }

    /// As the public constructor, with how long the engine is waited for (tests wait less).
    MarketDataSlotControl(final FixEngine engineArg, final @Nullable ClusterLineChannelBinding linesArg,
            final MarketDataSlotAssignments assignmentsArg, final MdSessionStates statesArg,
            final int outboundMarginArg, final long engineTimeoutNsArg) {
        this.engine = engineArg;
        this.lines = linesArg;
        this.assignments = assignmentsArg;
        this.states = statesArg;
        this.outboundMargin = outboundMarginArg;
        this.engineTimeoutNs = engineTimeoutNsArg;
    }

    /// The slot this process holds now.
    ///
    /// @return the slot, or -1 for none
    public int slot() {
        return slot;
    }

    /// Whether the acceptor is bound.
    ///
    /// @return whether bound
    public boolean bound() {
        return bound;
    }

    /// How far above a recorded checkpoint a resumed session's outbound sequence numbers start.
    ///
    /// @return the margin
    public int outboundMargin() {
        return outboundMargin;
    }

    /// This process now holds `held` (-1 for none).
    ///
    /// @param held the slot
    public void onSlot(final int held) {
        int previous = slot;
        slot = held;
        ClusterLineChannelBinding live = lines;
        if (live != null) {
            live.line(lineOf(held));
        }
        binder.execute(() -> moveAcceptor(previous, held));
    }

    /// The SBE feed's line a slot publishes: line A for slot 0, line B for slot 1, else none.
    ///
    /// @param held the slot, -1 for none
    /// @return the line, or `null`
    static ClusterLineChannelBinding.@Nullable Line lineOf(final int held) {
        return held == 0 ? ClusterLineChannelBinding.Line.A
                : held == 1 ? ClusterLineChannelBinding.Line.B : null;
    }

    /// On the binder thread: unbinds from a slot no longer held, binds for one now held.
    private void moveAcceptor(final int previous, final int held) {
        if (previous >= 0 && held != previous && bound) {
            unbind(); // its sessions belong to another slot now
        }
        if (held >= 0 && !bound) {
            bind();
        } else if (held < 0) {
            states.release();
        }
    }

    @Override
    public @Nullable String refusal(final String compId, final boolean resetSeqNum) {
        int held = slot;
        if (held < 0) {
            return "this market-data process holds no slot";
        }
        int assigned = assignments.slotOf(compId);
        if (assigned < 0) {
            return "no market-data slot is assigned to it (market-data-slot)";
        }
        if (assigned != held) {
            return "it is served by market-data slot " + assigned + "; this process holds slot " + held;
        }
        resets.put(compId, resetSeqNum);
        return null;
    }

    /// At a participant's session acquisition, before its Logon is answered: resumes the session
    /// recorded by another process, or starts it afresh.
    ///
    /// @param session the acquired session
    /// @return the recorded requests to make again when the session starts; empty if none
    public List<byte[]> resume(final Session session) {
        String compId = session.compositeKey().remoteCompId();
        boolean reset = Boolean.TRUE.equals(resets.remove(compId));
        MdSessionStates.State recorded = states.state(compId);
        if (reset || recorded == null) {
            states.restart(compId, session.lastReceivedMsgSeqNum(), session.lastSentMsgSeqNum());
            return List.of();
        }
        boolean resumed = false;
        if (session.lastReceivedMsgSeqNum() < recorded.inbound()) {
            session.lastReceivedMsgSeqNum(recorded.inbound());
            resumed = true;
        }
        if (session.lastSentMsgSeqNum() < recorded.outbound()) {
            session.lastSentMsgSeqNum(recorded.outbound() + outboundMargin);
            resumed = true;
        }
        if (!resumed) {
            states.restart(compId, session.lastReceivedMsgSeqNum(), session.lastSentMsgSeqNum());
            return List.of();
        }
        LOG.info("Market-data session {} resumed: inbound from {}, outbound from {}, {} requests to make again",
                compId, recorded.inbound(), session.lastSentMsgSeqNum(), recorded.requests().size());
        return MdSessionStates.requestsOf(recorded);
    }

    private void bind() {
        long deadline = System.nanoTime() + engineTimeoutNs;
        while (true) {
            Reply<?> reply = engine.bind();
            if (reply != null && await(reply) && reply.hasCompleted()) {
                bound = true;
                LOG.info("Market-data acceptor bound: this process holds slot {}", slot);
                return;
            }
            if (System.nanoTime() > deadline) {
                LOG.error("Market-data acceptor could not be bound for slot {}: {}", slot, failure(reply));
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
        }
    }

    /// What a failed bind's last reply says.
    ///
    /// @param reply the reply, or `null` for none
    /// @return the reason
    static @Nullable Object failure(final @Nullable Reply<?> reply) {
        if (reply == null) {
            return "no reply";
        }
        return reply.hasErrored() ? reply.error() : reply.state();
    }

    private void unbind() {
        Reply<?> reply = engine.unbind(true);
        if (reply != null) {
            await(reply);
        }
        bound = false;
        LOG.info("Market-data acceptor unbound, its sessions disconnected");
    }

    private boolean await(final Reply<?> reply) {
        long deadline = System.nanoTime() + engineTimeoutNs;
        while (reply.isExecuting()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            LockSupport.parkNanos(1_000_000L);
        }
        return true;
    }

    @Override
    public void close() {
        binder.shutdownNow();
    }
}

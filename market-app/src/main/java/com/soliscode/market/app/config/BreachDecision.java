/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.agrona.collections.IntHashSet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PublishedTotals;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.BlockSweep;
import com.soliscode.market.session.BreachDecider;
import com.soliscode.market.session.BreachState;
import com.soliscode.market.session.BreachTotals;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;

/// T-0587 (ADR 059, section 2) — this session process's part in deciding breach levels: the decider,
/// where this process is the decider (gateway 1 on a matching cluster, the one session process
/// elsewhere), and the thread it runs on.
///
/// - On a matching cluster with several gateways the decider runs on the totals thread
///   ([GatewayTotals]), after each step, and reads the copy of the other gateways' totals.
/// - Otherwise it runs on a thread of its own, `breach-decider`, every
///   [BreachDecider#EVALUATE_NANOS].
///
/// On a cluster it starts once the gateway has read its state back ([#setReady]); elsewhere at once.
public final class BreachDecision implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(BreachDecision.class);
    private static final String DECIDED = "The breach levels the decider set and released, by the level's action "
            + "(ADR 059)";

    private final @Nullable BreachDecider decider;
    private final @Nullable BreachTotals totals;
    private volatile BooleanSupplier ready;
    private volatile boolean stopped;
    private @Nullable Thread thread;

    /// Creates the decision.
    ///
    /// @param deciderArg the decider, or `null` where this process does not decide
    /// @param totalsArg the decider's totals, or `null` with no decider
    /// @param readyArg whether the decider may take up the shards' state and start
    BreachDecision(final @Nullable BreachDecider deciderArg,
            final @Nullable BreachTotals totalsArg, final BooleanSupplier readyArg) {
        this.decider = deciderArg;
        this.totals = totalsArg;
        this.ready = readyArg;
    }

    /// A process that does not decide.
    ///
    /// @return the decision
    static BreachDecision none() {
        return new BreachDecision(null, null, () -> false);
    }

    /// The decider.
    ///
    /// @return the decider, or `null` where this process does not decide
    public @Nullable BreachDecider decider() {
        return decider;
    }

    /// Sets whether the decider may start: on a matching cluster, once the gateway has read its state
    /// back.
    ///
    /// @param readyArg the test
    void setReady(final BooleanSupplier readyArg) {
        this.ready = readyArg;
    }

    /// Gives the decider the copy of the other gateways' totals (several gateways).
    ///
    /// @param copy the copy
    void setOthers(final PublishedTotals copy) {
        BreachTotals t = totals;
        if (t != null) {
            t.setOthers(copy);
        }
    }

    /// One step: starts the decider when it may, then ticks it. Called on the totals thread, or on the
    /// decider's own.
    ///
    /// @param publications the publications of the totals accepted so far (0 with no copy)
    void tick(final long publications) {
        BreachDecider d = decider;
        if (d == null) {
            return;
        }
        try {
            if (!d.started()) {
                if (!ready.getAsBoolean()) {
                    return;
                }
                d.start();
            }
            d.tick(publications);
        } catch (final RuntimeException e) {
            // The thread goes on: a fault in one step (a transport closing) must not end the decider.
            LOG.warn("Breach levels: a step of the decider failed", e);
        }
    }

    /// Starts the decider's own thread, where there is no totals thread to run it on.
    synchronized void startOwnThread() {
        if (decider == null || thread != null) {
            return;
        }
        Thread t = new Thread(() -> {
            while (!stopped) {
                tick(0L);
                LockSupport.parkNanos(BreachDecider.EVALUATE_NANOS);
            }
        }, "breach-decider");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    @Override
    public synchronized void close() {
        stopped = true;
        Thread t = thread;
        if (t != null) {
            try {
                t.join(TimeUnit.SECONDS.toMillis(5));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers for the configuration
    // -------------------------------------------------------------------------

    /// The `BREACH_LEVEL` command of a firm's state of one limit (ADR 059, section 3).
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @param state the whole state
    /// @return the command
    static MutableMatchingCommand command(final int firm, final BreachLimit limit, final BreachState state) {
        return command(firm, limit, state, 0L);
    }

    /// T-0588 (ADR 060, section 4): the `BREACH_LEVEL` command, naming the last release its decider
    /// has applied for the firm and limit (in `orderId`).
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @param state the whole state
    /// @param releaseReflected the shard-0 record number of the last release applied; 0 if none
    /// @return the command
    static MutableMatchingCommand command(final int firm, final BreachLimit limit, final BreachState state,
            final long releaseReflected) {
        return new MutableMatchingCommand()
                .orderId(releaseReflected)
                .commandType(CommandType.BREACH_LEVEL.wireValue())
                .instrumentId(-1)
                .firmId(firm)
                .side(limit.wireValue())
                .quantity(state.bits())
                .orderType(state.action().wireValue())
                .minQuantity(state.digest())
                .stopPrice(state.gapNanos())
                .price(state.operatorLimit());
    }

    /// T-0588 (ADR 060, section 4): an operator's `BREACH_RELEASE` of a firm's limit, which a gateway
    /// on a matching cluster sends to shard 0 for the deciding replica.
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @return the command
    static MutableMatchingCommand releaseCommand(final int firm, final BreachLimit limit) {
        return new MutableMatchingCommand()
                .commandType(CommandType.BREACH_RELEASE.wireValue())
                .instrumentId(-1)
                .firmId(firm)
                .side(limit.wireValue());
    }

    /// Sends to the one matching transport (off a cluster).
    ///
    /// @param transport the matching transport
    /// @return the sender
    static BreachDecider.Sender single(final Transport<MatchingCommand, MatchingEvent> transport) {
        return (shard, firm, limit, state) -> transport.send(command(firm, limit, state));
    }

    /// T-0587 review (ADR 059, section 5): off a cluster, a firm whose state the decider applies as
    /// `cancel-all` or `halt` has the gateway's suspended orders of the firm ended by the poller's block
    /// sweep at once ([BreachDecider#onCancelling]): the engine's record of the state goes to the event
    /// log alone, which the poller may never read.
    ///
    /// @param decider the decider, which applies each state locally (off a cluster)
    /// @param poller the outbound poller, or `null` where there is none
    static void followSuspended(final BreachDecider decider, final @Nullable ArtioOutboundEventPoller poller) {
        BlockSweep sweep = poller == null ? null : poller.blockSweep();
        if (sweep != null) {
            decider.onCancelling(sweep::endSuspended);
        }
    }

    /// The firms to evaluate: those with a configured session, and those with a list of their own;
    /// built again when the registry changes.
    ///
    /// @param sessions the configured sessions
    /// @param ownLists the firms with a list of their own
    /// @return the supplier; one thread at a time
    static Supplier<int[]> firms(final SessionRegistry sessions, final Set<Integer> ownLists) {
        return new Supplier<>() {
            private long version = Long.MIN_VALUE;
            private int[] firms = new int[0];

            @Override
            public int[] get() {
                long now = sessions.version();
                if (now != version) {
                    version = now;
                    IntHashSet all = new IntHashSet();
                    for (final SessionRegistry.SessionInfo info : sessions.sessions()) {
                        if (info.firmId() > 0) {
                            all.add(info.firmId());
                        }
                    }
                    for (final Integer firm : ownLists) {
                        all.add(firm);
                    }
                    int[] array = new int[all.size()];
                    IntHashSet.IntIterator values = all.iterator();
                    for (int i = 0; i < array.length; i++) {
                        array[i] = values.nextValue();
                    }
                    firms = array;
                }
                return firms;
            }
        };
    }

    /// Registers the decider's counter `session.breach-levels.decided`, tagged `action` (the level's)
    /// and `change` (`set` or `released`).
    ///
    /// @param registry the registry
    /// @param decider the decider
    static void meters(final MeterRegistry registry, final BreachDecider decider) {
        for (final BreachAction action : BreachAction.values()) {
            if (action == BreachAction.NONE) {
                continue;
            }
            String tag = action.name().toLowerCase(Locale.ROOT).replace('_', '-');
            FunctionCounter.builder("session.breach-levels.decided", decider, d -> d.setCount(action))
                    .description(DECIDED)
                    .tag("action", tag).tag("change", "set").register(registry);
            FunctionCounter.builder("session.breach-levels.decided", decider, d -> d.releasedCount(action))
                    .description(DECIDED)
                    .tag("action", tag).tag("change", "released").register(registry);
        }
    }
}

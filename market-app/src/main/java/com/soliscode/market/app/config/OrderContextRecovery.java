/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.EventLogCatchUpReader;
import com.soliscode.market.session.OrderContextLogWriter;
import com.soliscode.market.session.OrderContextStore;

/// The first of the two steps of a session process's recovery (T-0182, Feature 040 §6.2; ADR 020).
/// With persistence, at construction:
///   1. the order contexts are replayed from their log;
///   2. their fill state is brought up to the last event reported ([EventLogCatchUpReader#catchUp],
///      which keeps the last-trade updates back);
///   3. the check of moved participants is made, and a participant that fails stops the start.
///
/// The order-entry and FIXP acceptors' binds, and the outbound and RFQ pollers, wait for this bean
/// (`@DependsOn("orderContextRecovery")`), so when the check fails nothing has been held, bound or
/// sent, and neither reported position has moved. Undoing the move and starting again loses nothing.
///
/// The second step is [SessionContextRecoveryHook], which calls [#complete]. Without persistence
/// there is nothing to recover, and this bean does nothing.
public final class OrderContextRecovery {

    private static final Logger LOG = LoggerFactory.getLogger(OrderContextRecovery.class);

    private final @Nullable EventLogCatchUpReader catchUp;
    private final EventLogCatchUpReader.@Nullable CatchUpResult catchUpResult;

    /// Recovers the order contexts, and makes the check.
    ///
    /// @param store the order contexts
    /// @param writer their log's writer, which is attached to the store already; `null` without persistence
    /// @param eventLogCatchUp the event log's catch-up; `null` without persistence
    /// @param movedParticipants the check of moved participants, made once the contexts are recovered
    public OrderContextRecovery(final OrderContextStore store, final @Nullable OrderContextLogWriter writer,
            final @Nullable EventLogCatchUpReader eventLogCatchUp, final Runnable movedParticipants) {
        if (writer == null || eventLogCatchUp == null) {
            LOG.info("Order context recovery: persistence disabled, nothing to replay");
            this.catchUp = null;
            this.catchUpResult = null;
            return;
        }
        store.replay();
        LOG.info("OrderContextStore replay complete: size={}", store.size());
        EventLogCatchUpReader.CatchUpResult result = eventLogCatchUp.catchUp();
        LOG.info("EventLog catch-up complete: events={}, highWatermark={}", result.eventCount(),
                result.highWatermark());
        movedParticipants.run();
        this.catchUp = eventLogCatchUp;
        this.catchUpResult = result;
    }

    /// Completes the event log's catch-up, once RFQ's is done: the last-trade updates are applied, and
    /// the outbound poller may read ([EventLogCatchUpReader#complete]).
    void complete() {
        EventLogCatchUpReader reader = catchUp;
        if (reader != null) {
            reader.complete();
        }
    }

    /// Returns whether there was anything to recover from.
    ///
    /// @return whether persistence is enabled
    public boolean persistenceEnabled() {
        return catchUpResult != null;
    }

    /// Returns the event log catch-up's result.
    ///
    /// @return the result, or `null` when persistence is disabled
    public EventLogCatchUpReader.@Nullable CatchUpResult catchUpResult() {
        return catchUpResult;
    }
}

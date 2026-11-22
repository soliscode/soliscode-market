/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import com.soliscode.market.matching.SyntheticMatchingCommand;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// A working [SyntheticMatchingCommand] for the spike's venues: the synthetic NEW_ORDERs a processor
/// builds for triggered stops are applied like any other command.
final class SpikeSyntheticCommand extends MutableMatchingCommand implements SyntheticMatchingCommand {

    @Override public SpikeSyntheticCommand commandType(final int v) { super.commandType(v); return this; }
    @Override public SpikeSyntheticCommand sessionId(final int v) { super.sessionId(v); return this; }
    @Override public SpikeSyntheticCommand instrumentId(final int v) { super.instrumentId(v); return this; }
    @Override public SpikeSyntheticCommand orderId(final long v) { super.orderId(v); return this; }
    @Override public SpikeSyntheticCommand side(final int v) { super.side(v); return this; }
    @Override public SpikeSyntheticCommand orderType(final int v) { super.orderType(v); return this; }
    @Override public SpikeSyntheticCommand accountId(final int v) { super.accountId(v); return this; }
    @Override public SpikeSyntheticCommand firmId(final int v) { super.firmId(v); return this; }
    @Override public SpikeSyntheticCommand price(final long v) { super.price(v); return this; }
    @Override public SpikeSyntheticCommand stopPrice(final long v) { super.stopPrice(v); return this; }
    @Override public SpikeSyntheticCommand quantity(final long v) { super.quantity(v); return this; }
    @Override public SpikeSyntheticCommand displayQuantity(final long v) { super.displayQuantity(v); return this; }
    @Override public SpikeSyntheticCommand minQuantity(final long v) { super.minQuantity(v); return this; }
    @Override public SpikeSyntheticCommand receiptTimestampNs(final long v) {
        super.receiptTimestampNs(v);
        return this;
    }
    @Override public SpikeSyntheticCommand clOrdId(final String v) { super.clOrdId(v); return this; }
}

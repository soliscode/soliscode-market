/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// A working [SyntheticMatchingCommand] for tests: the synthetic NEW_ORDERs a processor builds for
/// triggered stops and promoted orders are applied like any other command.
final class TestSyntheticCommand extends MutableMatchingCommand implements SyntheticMatchingCommand {

    @Override public TestSyntheticCommand commandType(final int v) { super.commandType(v); return this; }
    @Override public TestSyntheticCommand sessionId(final int v) { super.sessionId(v); return this; }
    @Override public TestSyntheticCommand instrumentId(final int v) { super.instrumentId(v); return this; }
    @Override public TestSyntheticCommand orderId(final long v) { super.orderId(v); return this; }
    @Override public TestSyntheticCommand side(final int v) { super.side(v); return this; }
    @Override public TestSyntheticCommand orderType(final int v) { super.orderType(v); return this; }
    @Override public TestSyntheticCommand accountId(final int v) { super.accountId(v); return this; }
    @Override public TestSyntheticCommand firmId(final int v) { super.firmId(v); return this; }
    @Override public TestSyntheticCommand price(final long v) { super.price(v); return this; }
    @Override public TestSyntheticCommand stopPrice(final long v) { super.stopPrice(v); return this; }
    @Override public TestSyntheticCommand quantity(final long v) { super.quantity(v); return this; }
    @Override public TestSyntheticCommand displayQuantity(final long v) { super.displayQuantity(v); return this; }
    @Override public TestSyntheticCommand minQuantity(final long v) { super.minQuantity(v); return this; }
    @Override public TestSyntheticCommand receiptTimestampNs(final long v) { super.receiptTimestampNs(v); return this; }
    @Override public TestSyntheticCommand clOrdId(final String v) { super.clOrdId(v); return this; }
}

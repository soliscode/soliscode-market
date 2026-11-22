/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import com.soliscode.market.matching.SyntheticMatchingCommand;

/// Mutable implementation of `SyntheticMatchingCommand` used by `MatchingConfiguration`
/// to provide a pre-allocated stop-trigger command to each [com.soliscode.market.matching.InstrumentProcessor].
///
/// This class lives in `market-app` — the only module permitted to depend on both
/// `market-transport` and `market-matching` simultaneously.
///
/// Thread safety: NOT thread-safe. Single-threaded use by owning `InstrumentProcessor`.
final class MutableSyntheticMatchingCommand implements SyntheticMatchingCommand {

    private int commandType;
    private int sessionId;
    private int instrumentId;
    private long orderId;
    private int side;
    private int orderType;
    private int accountId;
    private int firmId;
    private long price;
    private long stopPrice;
    private long quantity;
    private long displayQuantity;
    private long minQuantity;
    private long receiptTimestampNs;
    private String clOrdId = "";

    // --- MatchingCommand accessors ---

    @Override public int commandType()          { return commandType; }
    @Override public int sessionId()            { return sessionId; }
    @Override public int instrumentId()         { return instrumentId; }
    @Override public long orderId()             { return orderId; }
    @Override public int side()                 { return side; }
    @Override public int orderType()            { return orderType; }
    @Override public int accountId()            { return accountId; }
    @Override public int firmId()               { return firmId; }
    @Override public long price()               { return price; }
    @Override public long stopPrice()           { return stopPrice; }
    @Override public long quantity()            { return quantity; }
    @Override public long displayQuantity()     { return displayQuantity; }
    @Override public long minQuantity()         { return minQuantity; }
    @Override public long receiptTimestampNs()  { return receiptTimestampNs; }
    @Override public String clOrdId()           { return clOrdId; }

    // --- SyntheticMatchingCommand mutators ---

    @Override public MutableSyntheticMatchingCommand commandType(final int v) {
        this.commandType = v; return this; }
    @Override public MutableSyntheticMatchingCommand sessionId(final int v) {
        this.sessionId = v; return this; }
    @Override public MutableSyntheticMatchingCommand instrumentId(final int v) {
        this.instrumentId = v; return this; }
    @Override public MutableSyntheticMatchingCommand orderId(final long v) {
        this.orderId = v; return this; }
    @Override public MutableSyntheticMatchingCommand side(final int v) {
        this.side = v; return this; }
    @Override public MutableSyntheticMatchingCommand orderType(final int v) {
        this.orderType = v; return this; }
    @Override public MutableSyntheticMatchingCommand accountId(final int v) {
        this.accountId = v; return this; }
    @Override public MutableSyntheticMatchingCommand firmId(final int v) {
        this.firmId = v; return this; }
    @Override public MutableSyntheticMatchingCommand price(final long v) {
        this.price = v; return this; }
    @Override public MutableSyntheticMatchingCommand stopPrice(final long v) {
        this.stopPrice = v; return this; }
    @Override public MutableSyntheticMatchingCommand quantity(final long v) {
        this.quantity = v; return this; }
    @Override public MutableSyntheticMatchingCommand displayQuantity(final long v) {
        this.displayQuantity = v; return this; }
    @Override public MutableSyntheticMatchingCommand minQuantity(final long v) {
        this.minQuantity = v; return this; }
    @Override
    public MutableSyntheticMatchingCommand receiptTimestampNs(final long v) {
        this.receiptTimestampNs = v; return this;
    }
    @Override
    public MutableSyntheticMatchingCommand clOrdId(final String v) {
        this.clOrdId = v != null ? v : ""; return this;
    }

    @Override
    public void reset() {
        commandType = 0; sessionId = 0; instrumentId = 0; orderId = 0;
        side = 0; orderType = 0; accountId = 0; firmId = 0;
        price = 0; stopPrice = 0; quantity = 0; displayQuantity = 0;
        minQuantity = 0; receiptTimestampNs = 0; clOrdId = "";
    }
}

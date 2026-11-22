/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0034 / ADR-034 — end-to-end system test for the **FIXT.1.1 /
/// application-version** market-data path. Drives a `BeginString=FIXT.1.1`
/// logon (with `DefaultApplVerID (1137) = 9`, FIX 5.0 SP2) negotiated by the
/// venue's `MdLogonAuthenticationStrategy`, then subscribes and asserts the
/// `MarketDataSnapshotFullRefresh (35=W)` is delivered framed with the FIXT.1.1
/// dialect header — `ApplVerID (1128) = 9` — by the `fix.5.0sp2.standard`
/// plugin. The `ARTIOFIXTMD` SenderCompID is mapped to that plugin in
/// `application-topology-a.yml`.
///
/// Registered in `ForkGroup4Suite` (colocated with the incremental MD tests).
class MarketDataFixt11SystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// `ApplVerID (1128)` tag — the FIXT.1.1 application-version field carried
    /// in the snapshot header for a FIX 5.0 SP2 dialect.
    private static final int TAG_APPL_VER_ID = 1128;
    private static final int TAG_BEGIN_STRING = 8;

    /// AC-FIXT-01: a FIXT.1.1 logon negotiates the FIX 5.0 SP2 application
    /// version, subscribes, and receives an initial snapshot framed with
    /// `BeginString=FIXT.1.1` + `ApplVerID=9` carrying the current book.
    @Test
    void fixt11LogonNegotiatesThenSubscribeReceivesFixtFramedSnapshot() {
        final String orderId = UUID.randomUUID().toString().substring(0, 8);

        // Rest a bid so the snapshot has a non-empty book to assert against.
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("75").price("96").build(), orderId);
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        // FIXT.1.1 logon (DefaultApplVerID=9). If negotiation (DIA-4/DIA-5)
        // failed the venue would reject the Logon and start() would throw.
        final ArtioMarketDataTestClient fixtClient =
                additionalFixtMarketDataClient("ARTIOFIXTMD", "9");
        assertThat(fixtClient.sessionId()).startsWith("FIXT.1.1:");

        fixtClient.subscribe("AAPL");

        final FixView snapshot = fixtClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(1)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("96"), new BigDecimal("75"));

        // The dialect-aware framer stamped the FIXT.1.1 header: BeginString
        // FIXT.1.1 + ApplVerID 9 (FIX 5.0 SP2).
        assertThat(snapshot.getString(TAG_BEGIN_STRING))
                .as("snapshot BeginString").isEqualTo("FIXT.1.1");
        assertThat(snapshot.isSetField(TAG_APPL_VER_ID))
                .as("snapshot carries ApplVerID (1128)").isTrue();
        assertThat(snapshot.getString(TAG_APPL_VER_ID))
                .as("snapshot ApplVerID = 9 (FIX 5.0 SP2)").isEqualTo("9");
    }

    /// AC-FIXT-02: an empty-book FIXT.1.1 subscription still receives an initial
    /// snapshot (NoMDEntries=0), proving the negotiated session delivers the
    /// synthetic initial snapshot like the FIX 4.4 path.
    @Test
    void fixt11EmptyBookSnapshotDelivered() {
        final ArtioMarketDataTestClient fixtClient =
                additionalFixtMarketDataClient("ARTIOFIXTMD", "9");

        fixtClient.subscribe("MSFT");

        final FixView snapshot = fixtClient.awaitSnapshotWith("MSFT", 0, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("MSFT")
                .hasEmptyBook();
        assertThat(snapshot.getString(TAG_APPL_VER_ID))
                .as("empty-book snapshot still FIXT-framed").isEqualTo("9");
    }
}

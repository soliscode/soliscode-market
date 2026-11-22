/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.artiogen.builder.SecurityStatusRequestEncoder;
import com.soliscode.market.session.artiogen.decoder.SecurityStatusRequestDecoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.builder.SessionHeaderEncoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of [SecurityStatusRequestHandlerTest] — verifies the Artio
/// sibling produces the same dispatch behaviour for inbound
/// `SecurityStatusRequest (35=e)` as the QFJ-side handler:
///
///   - `SubscriptionRequestType=0` (snapshot) sends one 35=f, opt-out unchanged
///   - `SubscriptionRequestType=1` (snapshot+updates) clears opt-out + snapshot
///   - `SubscriptionRequestType=2` (disable) sets opt-out, no snapshot
///   - Unknown symbol is silently ignored
@Tag("unit")
class ArtioSecurityStatusRequestHandlerTest {

    private static final String SESSION = "FIX.4.4:MARKET->CLIENT";

    private SessionTradingStateCache cache;
    private InMemoryInstrumentService instruments;
    private List<String> loggedIn;
    private List<String> captured;
    private ArtioSecurityStatusBroadcaster broadcaster;
    private ArtioSecurityStatusRequestHandler handler;

    @BeforeEach
    void setUp() {
        cache = new SessionTradingStateCache();
        instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(
                new Instrument(7, "INST-7", 100L, 0L, 0L, 1L, 0L,
                        TradingMode.ORDER, 0L, 0L, false, null, 0, 0L,
                        false, false, "DEFAULT", 0L, 0L),
                Principal.SYSTEM);
        loggedIn = new ArrayList<>();
        loggedIn.add(SESSION);
        captured = new ArrayList<>();
        MarketFeatureSet features = new MarketFeatureSet(
                null, null, null, null, null, null, null, null, null,
                EnumSet.of(MarketDataFeature.SECURITY_STATUS),
                null, null, null);
        broadcaster = new ArtioSecurityStatusBroadcaster(
                cache, instruments, () -> loggedIn, features,
                (enc, sid) -> { captured.add(sid); return true; });
        handler = new ArtioSecurityStatusRequestHandler(broadcaster, cache, instruments);
    }

    @Test
    @DisplayName("snapshot request sends one status and does not change opt out")
    void snapshotRequestSendsOneStatusAndDoesNotChangeOptOut() {
        cache.setState(7, TradingState.HALTED);
        captured.clear();

        handler.onSecurityStatusRequest(buildRequest("INST-7", '0'), SESSION);

        assertThat(captured).containsExactly(SESSION);
        assertThat(broadcaster.isOptedOut(SESSION)).isFalse();
    }

    @Test
    @DisplayName("snapshot plus updates clears opt out and sends snapshot")
    void snapshotPlusUpdatesClearsOptOutAndSendsSnapshot() {
        broadcaster.setOptOut(SESSION, true);
        assertThat(broadcaster.isOptedOut(SESSION)).isTrue();

        handler.onSecurityStatusRequest(buildRequest("INST-7", '1'), SESSION);

        assertThat(broadcaster.isOptedOut(SESSION)).isFalse();
        assertThat(captured).containsExactly(SESSION);
    }

    @Test
    @DisplayName("disable subscription sets opt out and sends nothing")
    void disableSubscriptionSetsOptOutAndSendsNothing() {
        handler.onSecurityStatusRequest(buildRequest("INST-7", '2'), SESSION);

        assertThat(broadcaster.isOptedOut(SESSION)).isTrue();
        assertThat(captured).isEmpty();
    }

    @Test
    @DisplayName("unknown symbol is ignored")
    void unknownSymbolIsIgnored() {
        handler.onSecurityStatusRequest(buildRequest("MISSING", '0'), SESSION);

        assertThat(captured).isEmpty();
        assertThat(broadcaster.isOptedOut(SESSION)).isFalse();
    }

    /// Builds a `SecurityStatusRequest` decoder by round-tripping
    /// through Artio's own encoder. This is the moral equivalent of
    /// the QFJ-side `buildRequest(...)` which creates a
    /// `QuickFIX/J Message` and hands it to the handler directly: here
    /// we encode then decode so the test exercises the full
    /// strict-decode path the production `ArtioSessionHandler` will
    /// take in T-0129.
    private static SecurityStatusRequestDecoder buildRequest(final String symbol,
                                                              final char subscriptionRequestType) {
        SecurityStatusRequestEncoder encoder = new SecurityStatusRequestEncoder();
        encoder.securityStatusReqID("REQ-1");
        encoder.instrument().symbol(symbol);
        encoder.subscriptionRequestType(subscriptionRequestType);
        SessionHeaderEncoder header = encoder.header();
        header.beginString("FIX.4.4");
        header.senderCompID("CLIENT");
        header.targetCompID("MARKET");
        header.msgSeqNum(1);
        header.sendingTime("20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII));

        UnsafeBuffer buffer = new UnsafeBuffer(new byte[4 * 1024]);
        MutableAsciiBuffer ascii = new MutableAsciiBuffer(buffer);
        long result = encoder.encode(ascii, 0);
        int offset = Encoder.offset(result);
        int length = Encoder.length(result);

        SecurityStatusRequestDecoder decoder = new SecurityStatusRequestDecoder();
        decoder.decode(ascii, offset, length);
        return decoder;
    }
}

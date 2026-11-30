/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;

import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.decoder.SessionHeaderDecoder;
import uk.co.real_logic.artio.fixt.decoder.LogonDecoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0034 / ADR-034 — unit tests for [MdLogonAuthenticationStrategy]: the MD
/// acceptor's BeginString / DefaultApplVerID extraction and its delegation to
/// [SessionDialectResolver#resolveAtLogon] (DIA-4 / DIA-5). The resolver's own
/// rule coverage lives in `SessionDialectResolverTest`; these tests verify the
/// adapter wiring and the accept/reject mapping.
final class MdLogonAuthenticationStrategyTest {

    private static final PluginManifest FIX44 = new PluginManifest(
            "fix.4.4.standard", 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0);
    private static final PluginManifest FIX50SP2 = new PluginManifest(
            "fix.5.0sp2.standard", 1, "FIXT.1.1", Optional.empty(), Optional.of("9"), 0);

    private final SessionDialectResolver resolver = new SessionDialectResolver(
            Map.of("MD44", "fix.4.4.standard", "FIXTMD", "fix.5.0sp2.standard"),
            formatId -> switch (formatId) {
                case "fix.4.4.standard" -> Optional.of(DialectIdentity.of(FIX44));
                case "fix.5.0sp2.standard" -> Optional.of(DialectIdentity.of(FIX50SP2));
                default -> Optional.empty();
            },
            "fix.4.4.standard");

    private final MdLogonAuthenticationStrategy strategy =
            new MdLogonAuthenticationStrategy(resolver);

    /// T-0259 — the venue's limit on market-data sessions: a new session is refused once the
    /// others reach it; a client logging on again does not count against itself.
    @Test
    @DisplayName("a logon past the venues session limit is refused")
    void aLogonPastTheVenuesSessionLimitIsRefused() {
        final Map<String, Integer> othersByCompId = Map.of("MD44", 2, "SOMEONE", 1);
        final MdLogonAuthenticationStrategy limited =
                new MdLogonAuthenticationStrategy(resolver, othersByCompId::get, 2);

        assertThat(limited.authenticate(logon("FIX.4.4", "MD44"))).as("two others: at the limit").isFalse();
        assertThat(limited.authenticate(logon("FIX.4.4", "SOMEONE"))).as("one other").isTrue();
    }

    @Test
    void acceptsFix44LogonBoundToFix44Dialect() {
        final AbstractLogonDecoder logon = logon("FIX.4.4", "MD44");
        assertThat(strategy.authenticate(logon)).isTrue();
    }

    @Test
    void acceptsUnmappedFix44LogonViaDefaultDialect() {
        final AbstractLogonDecoder logon = logon("FIX.4.4", "SOMEONE");
        assertThat(strategy.authenticate(logon)).isTrue();
    }

    @Test
    void rejectsFixtLogonMissingDefaultApplVerId() {
        // A plain (non-FIXT) decoder carries no DefaultApplVerID, so the FIXT.1.1
        // beginString yields an APPLVERID_MISMATCH (DIA-5) — rejected.
        final AbstractLogonDecoder logon = logon("FIXT.1.1", "FIXTMD");
        assertThat(strategy.authenticate(logon)).isFalse();
    }

    @Test
    void rejectsBeginStringMismatchAgainstBoundDialect() {
        // FIXTMD is bound to the FIXT.1.1 plugin; a FIX.4.4 BeginString from it
        // is a BEGINSTRING_MISMATCH (DIA-4) — rejected.
        final AbstractLogonDecoder logon = logon("FIX.4.4", "FIXTMD");
        assertThat(strategy.authenticate(logon)).isFalse();
    }

    @Test
    @DisplayName("a FIXT logon naming its DefaultApplVerID is accepted")
    void aFixtLogonNamingItsDefaultApplVerIdIsAccepted() {
        assertThat(strategy.authenticate(fixtLogon("FIXTMD", "9"))).isTrue();
    }

    @Test
    @DisplayName("a FIXT logon with an empty DefaultApplVerID is refused as absent")
    void aFixtLogonWithAnEmptyDefaultApplVerIdIsRefusedAsAbsent() {
        assertThat(strategy.authenticate(fixtLogon("FIXTMD", ""))).isFalse();
    }

    /// T-0266 — the slot gate hears the CompID and whether the Logon resets; a refusal rejects it.
    @Test
    @DisplayName("the slot gate refuses or admits the logon")
    void theSlotGateRefusesOrAdmitsTheLogon() {
        final List<String> heard = new ArrayList<>();
        strategy.gate((compId, reset) -> {
            heard.add(compId + ":" + reset);
            return "SOMEONE".equals(compId) ? "not this slot" : null;
        });

        assertThat(strategy.authenticate(logon("FIX.4.4", "SOMEONE"))).isFalse();
        final AbstractLogonDecoder resetting = logon("FIX.4.4", "MD44");
        when(resetting.hasResetSeqNumFlag()).thenReturn(true);
        when(resetting.resetSeqNumFlag()).thenReturn(true);
        assertThat(strategy.authenticate(resetting)).isTrue();
        final AbstractLogonDecoder flagNo = logon("FIX.4.4", "MD44");
        when(flagNo.hasResetSeqNumFlag()).thenReturn(true);
        assertThat(strategy.authenticate(flagNo)).isTrue();

        assertThat(heard).containsExactly("SOMEONE:false", "MD44:true", "MD44:false");
    }

    @Test
    @DisplayName("a limit with no session count or of zero refuses nothing")
    void aLimitWithNoSessionCountOrOfZeroRefusesNothing() {
        assertThat(new MdLogonAuthenticationStrategy(resolver, null, 1)
                .authenticate(logon("FIX.4.4", "MD44"))).isTrue();
        assertThat(new MdLogonAuthenticationStrategy(resolver, compId -> 5, 0)
                .authenticate(logon("FIX.4.4", "MD44"))).isTrue();
    }

    private static AbstractLogonDecoder fixtLogon(final String senderCompId, final String defaultApplVerId) {
        final LogonDecoder logon = mock(LogonDecoder.class);
        final uk.co.real_logic.artio.fixt.decoder.HeaderDecoder header =
                mock(uk.co.real_logic.artio.fixt.decoder.HeaderDecoder.class);
        when(logon.header()).thenReturn(header);
        when(header.beginString()).thenReturn("FIXT.1.1".toCharArray());
        when(header.beginStringLength()).thenReturn("FIXT.1.1".length());
        when(header.senderCompID()).thenReturn(senderCompId.toCharArray());
        when(header.senderCompIDLength()).thenReturn(senderCompId.length());
        when(logon.defaultApplVerID()).thenReturn(defaultApplVerId.toCharArray());
        when(logon.defaultApplVerIDLength()).thenReturn(defaultApplVerId.length());
        return logon;
    }

    private static AbstractLogonDecoder logon(final String beginString, final String senderCompId) {
        final AbstractLogonDecoder logon = mock(AbstractLogonDecoder.class);
        final SessionHeaderDecoder header = mock(SessionHeaderDecoder.class);
        when(logon.header()).thenReturn(header);
        when(header.beginString()).thenReturn(beginString.toCharArray());
        when(header.beginStringLength()).thenReturn(beginString.length());
        when(header.senderCompID()).thenReturn(senderCompId.toCharArray());
        when(header.senderCompIDLength()).thenReturn(senderCompId.length());
        return logon;
    }
}

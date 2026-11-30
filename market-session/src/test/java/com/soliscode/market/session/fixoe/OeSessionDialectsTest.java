/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.OeSessionDialects.LogonRefusal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0181 (Feature 040 Rules NEG-1, NEG-3, NEG-5, design §6.1): the order-entry sessions' dialects:
/// what a Logon is refused for, what it records, and what each hand-over binds.
@Tag("unit")
class OeSessionDialectsTest {

    private static final Set<String> FIX44_ONLY = Set.of("FIX.4.4");
    private static final List<OeFixFormatPlugin> PLUGINS = List.of(TestDialects.standard(), TestDialects.other44(),
            TestDialects.fixt(), TestDialects.fix42());

    private static OeSessionDialects dialects(final Map<String, String> mapping, final boolean negotiation) {
        Map<String, DialectIdentity> identities = new HashMap<>();
        PLUGINS.forEach(p -> identities.put(p.manifest().formatId(), DialectIdentity.of(p.manifest())));
        SessionDialectResolver resolver = new SessionDialectResolver(mapping,
                id -> Optional.ofNullable(identities.get(id)), TestDialects.STANDARD);
        return new OeSessionDialects(PLUGINS, TestDialects.STANDARD, resolver, negotiation, FIX44_ONLY);
    }

    private static OeSessionDialects negotiating() {
        return dialects(Map.of("MAPPED", TestDialects.OTHER_44, "FIXTCLIENT", TestDialects.FIXT,
                "OLDCLIENT", TestDialects.FIX42), true);
    }

    @Test
    @DisplayName("a mapped sender's Logon is recorded for its connection and bound at the acquisition")
    void aMappedSendersLogonIsRecordedForItsConnectionAndBoundAtTheAcquisition() {
        OeSessionDialects d = negotiating();

        assertThat(d.onLogon("MAPPED", "FIX.4.4", null, 10L)).isNull();
        assertThat(d.onAcquired(1L, "MAPPED", 10L, "FIX.4.4")).isNull();

        assertThat(d.forSession(1L).formatId()).isEqualTo(TestDialects.OTHER_44);
    }

    @Test
    @DisplayName("an unmapped sender gets the default dialect")
    void anUnmappedSenderGetsTheDefaultDialect() {
        OeSessionDialects d = negotiating();

        assertThat(d.onLogon("ANYONE", "FIX.4.4", null, 11L)).isNull();
        assertThat(d.onAcquired(2L, "ANYONE", 11L, "FIX.4.4")).isNull();

        assertThat(d.forSession(2L).formatId()).isEqualTo(TestDialects.STANDARD);
        assertThat(d.forSession(99L)).as("an id with no binding").isSameAs(d.defaultDialect());
    }

    @Test
    @DisplayName("a Logon of another BeginString than its dialect's is refused with the resolver's reason")
    void aLogonOfAnotherBeginStringIsRefusedWithTheResolversReason() {
        LogonRefusal refusal = negotiating().onLogon("MAPPED", "FIXT.1.1", null, 12L);

        assertThat(refusal).isNotNull();
        assertThat(refusal.isSilent()).isFalse();
        assertThat(refusal.text()).isEqualTo("BEGINSTRING_MISMATCH: expected=FIX.4.4 received=FIXT.1.1");
    }

    @Test
    @DisplayName("a FIXT.1.1 Logon to a FIXT.1.1 dialect is refused before the ApplVerID check")
    void aFixtLogonToAFixtDialectIsRefusedBeforeTheApplVerIdCheck() {
        // With no FIXT.1.1 dictionary the engine decodes the Logon with the FIX 4.4 codecs: no 1137.
        LogonRefusal refusal = negotiating().onLogon("FIXTCLIENT", "FIXT.1.1", null, 13L);

        assertThat(refusal).isNotNull();
        assertThat(refusal.text())
                .isEqualTo("UNSUPPORTED_DIALECT: FIXT.1.1 order entry (test.fix.5.0sp2.oe) is not supported");
    }

    @Test
    @DisplayName("a FIX.4.2 Logon to a FIX.4.2 dialect is refused: no session dictionary")
    void aFix42LogonToAFix42DialectIsRefused() {
        LogonRefusal refusal = negotiating().onLogon("OLDCLIENT", "FIX.4.2", null, 14L);

        assertThat(refusal).isNotNull();
        assertThat(refusal.text())
                .isEqualTo("UNSUPPORTED_DIALECT: FIX.4.2 order entry (test.fix.4.2.oe) is not supported");
    }

    @Test
    @DisplayName("a FIX.4.4 Logon from a sender mapped to a FIXT.1.1 dialect gets the resolver's mismatch")
    void aFix44LogonFromASenderMappedToAFixtDialectGetsTheMismatch() {
        LogonRefusal refusal = negotiating().onLogon("FIXTCLIENT", "FIX.4.4", null, 15L);

        assertThat(refusal).isNotNull();
        assertThat(refusal.text()).isEqualTo("BEGINSTRING_MISMATCH: expected=FIXT.1.1 received=FIX.4.4");
    }

    @Test
    @DisplayName("a FIXT.1.1 Logon to a FIXT.1.1 default dialect is refused too")
    void aFixtLogonToAFixtDefaultIsRefused() {
        Map<String, DialectIdentity> identities = new HashMap<>();
        PLUGINS.forEach(p -> identities.put(p.manifest().formatId(), DialectIdentity.of(p.manifest())));
        SessionDialectResolver resolver = new SessionDialectResolver(Map.of(),
                id -> Optional.ofNullable(identities.get(id)), TestDialects.FIXT);
        OeSessionDialects d = new OeSessionDialects(PLUGINS, TestDialects.STANDARD, resolver, true,
                Set.of("FIX.4.4", "FIX.4.2"));

        LogonRefusal refusal = d.onLogon("ANYONE", "FIXT.1.1", "9", 16L);

        assertThat(refusal).isNotNull();
        assertThat(refusal.text()).startsWith("UNSUPPORTED_DIALECT: FIXT.1.1");
    }

    @Test
    @DisplayName("a sender mapped to a format id no plugin has is refused")
    void aSenderMappedToAnUnloadedFormatIdIsRefused() {
        LogonRefusal refusal = dialects(Map.of("GHOST", "not.loaded"), true).onLogon("GHOST", "FIX.4.4", null, 17L);

        assertThat(refusal).isNotNull();
        assertThat(refusal.text()).isEqualTo("DIALECT_NOT_LOADED: not.loaded");
    }

    @Test
    @DisplayName("with negotiation off every session gets the default, and another BeginString is refused silently")
    void withNegotiationOffEverySessionGetsTheDefault() {
        OeSessionDialects d = dialects(Map.of("MAPPED", TestDialects.OTHER_44), false);

        assertThat(d.negotiation()).isFalse();
        assertThat(d.onLogon("MAPPED", "FIX.4.4", null, 18L)).isNull();
        assertThat(d.onAcquired(3L, "MAPPED", 18L, "FIX.4.4")).isNull();
        assertThat(d.forSession(3L).formatId()).isEqualTo(TestDialects.STANDARD);

        LogonRefusal refusal = d.onLogon("MAPPED", "FIXT.1.1", null, 19L);
        assertThat(refusal).isNotNull();
        assertThat(refusal.isSilent()).isTrue();
    }

    @Test
    @DisplayName("each connection takes only its own record: a second Logon of one CompID does not replace the first")
    void eachConnectionTakesOnlyItsOwnRecord() {
        OeSessionDialects d = negotiating();
        assertThat(d.onLogon("MAPPED", "FIX.4.4", null, 20L)).isNull();
        // A second connection of the same CompID, authenticated before Artio refuses it as a duplicate.
        assertThat(d.onLogon("MAPPED", "FIX.4.4", null, 21L)).isNull();
        d.onConnectionClosed(21L);

        assertThat(d.onAcquired(4L, "MAPPED", 20L, "FIX.4.4")).isNull();

        assertThat(d.forSession(4L).formatId()).isEqualTo(TestDialects.OTHER_44);
    }

    @Test
    @DisplayName("a record dropped when its connection closes is not taken")
    void aRecordDroppedWhenItsConnectionClosesIsNotTaken() {
        OeSessionDialects d = dialects(Map.of(), true);
        assertThat(d.onLogon("ANYONE", "FIX.4.4", null, 22L)).isNull();
        d.onConnectionClosed(22L);

        d.onLogonWithoutAcquisition(5L, 22L);

        assertThat(d.forSession(5L)).as("nothing bound").isSameAs(d.defaultDialect());
    }

    @Test
    @DisplayName("a hand-over with no Logon keeps the binding this process holds")
    void aHandOverWithNoLogonKeepsTheBinding() {
        OeSessionDialects d = negotiating();
        d.onLogon("MAPPED", "FIX.4.4", null, 23L);
        d.onAcquired(6L, "MAPPED", 23L, "FIX.4.4");

        // A hand-back after a library stall: the same connection, no record left.
        assertThat(d.onAcquired(6L, "MAPPED", 23L, "FIX.4.4")).isNull();

        assertThat(d.forSession(6L).formatId()).isEqualTo(TestDialects.OTHER_44);
    }

    @Test
    @DisplayName("a session with no binding in this process is resolved: a spare's takeover")
    void aSessionWithNoBindingIsResolved() {
        OeSessionDialects d = negotiating();

        assertThat(d.onAcquired(7L, "MAPPED", 24L, "FIX.4.4")).isNull();

        assertThat(d.forSession(7L).formatId()).isEqualTo(TestDialects.OTHER_44);
    }

    @Test
    @DisplayName("with no binding, a sender mapped to nothing loaded, or negotiation off, gets the default")
    void withNoBindingAnUnloadedMappingOrNegotiationOffGetsTheDefault() {
        OeSessionDialects ghost = dialects(Map.of("GHOST", "not.loaded"), true);
        OeSessionDialects off = dialects(Map.of("MAPPED", TestDialects.OTHER_44), false);
        OeSessionDialects single = OeSessionDialects.single(TestDialects.standard());

        assertThat(ghost.onAcquired(10L, "GHOST", 31L, "FIX.4.4")).isNull();
        assertThat(off.onAcquired(10L, "MAPPED", 31L, "FIX.4.4")).isNull();
        assertThat(single.onAcquired(10L, "MAPPED", 31L, "FIX.4.4")).isNull();

        assertThat(ghost.forSession(10L)).isSameAs(ghost.defaultDialect());
        assertThat(off.forSession(10L)).isSameAs(off.defaultDialect());
        assertThat(single.forSession(10L)).isSameAs(single.defaultDialect());
        assertThat(off.boundSessions()).as("the default is no entry: nothing copied").isZero();
        assertThat(single.boundSessions()).isZero();
    }

    @Test
    @DisplayName("a resolved dialect of another BeginString than the session's binds the default and says why")
    void aResolvedDialectOfAnotherBeginStringBindsTheDefault() {
        OeSessionDialects d = negotiating();

        String why = d.onAcquired(8L, "FIXTCLIENT", 25L, "FIX.4.4");

        assertThat(why).contains("test.fix.5.0sp2.oe").contains("FIXT.1.1").contains("FIX.4.4");
        assertThat(d.forSession(8L)).isSameAs(d.defaultDialect());
    }

    @Test
    @DisplayName("a Logon reaching a session already held re-binds it to the Logon's dialect")
    void aLogonReachingASessionAlreadyHeldRebindsIt() {
        OeSessionDialects d = negotiating();
        d.onAcquired(9L, "ANYONE", 26L, "FIX.4.4");
        assertThat(d.forSession(9L).formatId()).isEqualTo(TestDialects.STANDARD);
        // The record names the mapped dialect (as a Logon of another configuration would).
        OeSessionDialects mapped = negotiating();
        mapped.onAcquired(9L, "MAPPED", 26L, "FIX.4.4");
        mapped.onLogon("MAPPED", "FIX.4.4", null, 27L);

        mapped.onLogonWithoutAcquisition(9L, 27L);
        d.onLogonWithoutAcquisition(9L, 28L);

        assertThat(mapped.forSession(9L).formatId()).isEqualTo(TestDialects.OTHER_44);
        assertThat(d.forSession(9L).formatId()).as("a reset while connected: no record, kept")
                .isEqualTo(TestDialects.STANDARD);
        assertThat(mapped.boundSessions()).isOne();
        // Back to the default: the other dialect's entry is replaced, not left.
        mapped.onLogon("ANYONE", "FIX.4.4", null, 29L);
        mapped.onLogonWithoutAcquisition(9L, 29L);
        assertThat(mapped.forSession(9L)).isSameAs(mapped.defaultDialect());
    }

    @Test
    @DisplayName("a default dialect with no session dictionary, or no plugin, is refused")
    void aDefaultWithNoSessionDictionaryOrNoPluginIsRefused() {
        assertThatThrownBy(() -> new OeSessionDialects(PLUGINS, TestDialects.FIXT, null, false, FIX44_ONLY))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("FIXT.1.1");
        assertThatThrownBy(() -> new OeSessionDialects(PLUGINS, "missing", null, false, FIX44_ONLY))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("missing");
    }

    @Test
    @DisplayName("each dialect carries its framing bytes, capabilities and reject text")
    void eachDialectCarriesItsFramingBytesCapabilitiesAndRejectText() {
        OeSessionDialects d = negotiating();
        OeSessionDialects.Dialect fixt = d.byFormatId(TestDialects.FIXT);
        OeSessionDialects.Dialect other = d.byFormatId(TestDialects.OTHER_44);

        assertThat(fixt).isNotNull();
        assertThat(other).isNotNull();
        assertThat(new String(fixt.beginStringPrefix(), StandardCharsets.US_ASCII)).isEqualTo("8=FIXT.1.1");
        assertThat(new String(fixt.applVerId(), StandardCharsets.US_ASCII)).isEqualTo("9");
        assertThat(fixt.isFixt()).isTrue();
        assertThat(other.isFixt()).isFalse();
        assertThat(other.supportsInbound("D")).isTrue();
        assertThat(other.supportsInbound("q")).isFalse();
        assertThat(other.unsupportedText()).isEqualTo("Unsupported message type for dialect test.fix.4.4.oe");
        assertThat(other.bodyCapacity()).isEqualTo(8 * 1024);
        assertThat(other.plugin().manifest().formatId()).isEqualTo(TestDialects.OTHER_44);
        assertThat(other).hasToString(TestDialects.OTHER_44);
        assertThat(d.hasSessionDictionary(other)).isTrue();
        assertThat(d.hasSessionDictionary(fixt)).isFalse();
        assertThat(d.byFormatId("missing")).isNull();
        assertThat(d.beginStrings()).containsExactlyInAnyOrder("FIX.4.4", "FIXT.1.1", "FIX.4.2");
        assertThat(d.formatIds()).hasSize(4);
        assertThat(d.maxBodyBytes()).isPositive();
        assertThat(d.negotiation()).isTrue();
    }

    @Test
    @DisplayName("a single-dialect table binds nothing and negotiates nothing")
    void aSingleDialectTableNegotiatesNothing() {
        OeSessionDialects d = OeSessionDialects.single(TestDialects.standard());

        assertThat(d.negotiation()).isFalse();
        assertThat(d.onLogon("ANYONE", "FIX.4.4", null, 30L)).isNull();
        assertThat(d.defaultDialect().formatId()).isEqualTo(TestDialects.STANDARD);
    }
}

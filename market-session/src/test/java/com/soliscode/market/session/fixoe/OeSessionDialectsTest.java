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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.OeSessionDialects.LogonRefusal;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0181 (Feature 040 Rules NEG-1, NEG-3, NEG-5, design §6.1): the order-entry sessions' dialects:
/// what a Logon is refused for, what it records, and what each hand-over binds.
@Tag("unit")
class OeSessionDialectsTest {

    private static final OeSessionSetup FIX44_ONLY = OeSessionSetup.oneVersion("FIX.4.4");
    private static final OeSessionSetup BY_VERSION = OeSessionSetup.byVersion("FIX.4.4");
    private static final List<OeFixFormatPlugin> PLUGINS = List.of(TestDialects.standard(), TestDialects.other44(),
            TestDialects.fixt(), TestDialects.fix42());

    private static OeSessionDialects dialects(final Map<String, String> mapping, final boolean negotiation) {
        return dialects(PLUGINS, TestDialects.STANDARD, mapping, negotiation, FIX44_ONLY);
    }

    private static OeSessionDialects dialects(final List<OeFixFormatPlugin> plugins, final String defaultId,
            final Map<String, String> mapping, final boolean negotiation, final OeSessionSetup setup) {
        Map<String, DialectIdentity> identities = new HashMap<>();
        plugins.forEach(p -> identities.put(p.manifest().formatId(), DialectIdentity.of(p.manifest())));
        SessionDialectResolver resolver = new SessionDialectResolver(mapping,
                id -> Optional.ofNullable(identities.get(id)), defaultId);
        return new OeSessionDialects(plugins, defaultId, resolver, negotiation, setup,
                new Fix44OeStandardPlugin());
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
                FIX44_ONLY,
                new Fix44OeStandardPlugin());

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

        d.onLogonWithoutAcquisition(5L, "ANYONE", 22L, "FIX.4.4");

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
    @DisplayName("T-0182: a mapping that cannot be bound leaves the default current, and its Logons are refused")
    void aMappingThatCannotBeBoundLeavesTheDefaultCurrent() {
        OeSessionDialects one = negotiating();
        assertThat(one.currentDialect("MAPPED").formatId()).isEqualTo(TestDialects.OTHER_44);
        for (final String compId : new String[] {"FIXTCLIENT", "OLDCLIENT", "ANYONE"}) {
            assertThat(one.currentDialect(compId)).as(compId).isSameAs(one.defaultDialect());
            assertThat(one.onAcquired(8L, compId, 25L, "FIX.4.4")).as(compId).isNull();
        }
        assertThat(one.forSession(8L)).isSameAs(one.defaultDialect());

        OeSessionDialects versions = dialects(PLUGINS, TestDialects.STANDARD, Map.of("FIXTCLIENT",
                TestDialects.FIXT, "OLDCLIENT", TestDialects.FIX42), true, BY_VERSION);
        assertThat(versions.currentDialect("FIXTCLIENT").formatId()).isEqualTo(TestDialects.FIXT);
        assertThat(versions.currentDialect("OLDCLIENT")).isSameAs(versions.defaultDialect());
        assertThat(dialects(PLUGINS, TestDialects.STANDARD, Map.of("FIXTCLIENT", TestDialects.FIXT), false,
                BY_VERSION).currentDialect("FIXTCLIENT").formatId()).as("negotiation off")
                .isEqualTo(TestDialects.STANDARD);
    }

    @Test
    @DisplayName("T-0182: only ApplVerID 9 is supported, checked after the dictionary and before the Logon's 1137")
    void onlyApplVerId9IsSupported() {
        List<OeFixFormatPlugin> plugins = List.of(TestDialects.standard(), TestDialects.fixtSp1());
        Map<String, String> mapping = Map.of("SP1", TestDialects.FIXT_SP1);
        OeSessionDialects d = dialects(plugins, TestDialects.STANDARD, mapping, true, BY_VERSION);
        OeSessionDialects.Dialect sp1 = d.byFormatId(TestDialects.FIXT_SP1);
        assertThat(d.hasSessionDictionary(sp1)).isTrue();
        assertThat(d.canBind(sp1)).isFalse();
        assertThat(d.currentDialect("SP1")).isSameAs(d.defaultDialect());
        for (final String applVerId : new String[] {"8", "9", null}) {
            assertThat(d.onLogon("SP1", "FIXT.1.1", applVerId, 30L)).isEqualTo(new LogonRefusal(
                    "UNSUPPORTED_DIALECT: FIXT.1.1 order entry (test.fix.5.0sp1.oe) is not supported"));
        }
        assertThat(d.onLogon("SP1", "FIX.4.4", null, 30L)).isEqualTo(new LogonRefusal(
                "BEGINSTRING_MISMATCH: expected=FIXT.1.1 received=FIX.4.4"));

        assertThatThrownBy(() -> dialects(plugins, TestDialects.FIXT_SP1, Map.of(), true, BY_VERSION))
                .hasMessage("The default order-entry dialect 'test.fix.5.0sp1.oe' has ApplVerID 8, but FIXT.1.1 "
                        + "order entry supports only ApplVerID 9");
        assertThatThrownBy(() -> dialects(plugins, TestDialects.FIXT_SP1, Map.of(), true, FIX44_ONLY))
                .hasMessageContaining("has no session dictionary (it has [FIX.4.4]); it is not supported yet");
        assertThatThrownBy(() -> dialects(PLUGINS, TestDialects.FIX42, Map.of(), true, BY_VERSION))
                .hasMessageContaining("has no session dictionary (it has [FIX.4.4, FIXT.1.1]); it is not "
                        + "supported yet");
    }

    @Test
    @DisplayName("T-0182: a FIXT.1.1 Logon needs the dialect's 1137")
    void aFixtLogonNeedsTheDialects1137() {
        OeSessionDialects d = dialects(PLUGINS, TestDialects.FIXT, Map.of(), true, BY_VERSION);
        assertThat(d.onLogon("ANYONE", "FIXT.1.1", "9", 30L)).isNull();
        assertThat(d.onLogon("ANYONE", "FIXT.1.1", "8", 31L))
                .isEqualTo(new LogonRefusal("APPLVERID_MISMATCH: expected=9 received=8"));
        assertThat(d.onLogon("ANYONE", "FIXT.1.1", null, 31L))
                .isEqualTo(new LogonRefusal("APPLVERID_MISMATCH: expected=9 received=<absent>"));
        OeSessionDialects off = dialects(PLUGINS, TestDialects.FIXT, Map.of(), false, BY_VERSION);
        assertThat(off.onLogon("ANYONE", "FIXT.1.1", "9", 33L)).isNull();
        assertThat(off.onLogon("ANYONE", "FIXT.1.1", "7", 34L)).as("with negotiation off too")
                .isEqualTo(new LogonRefusal("APPLVERID_MISMATCH: expected=9 received=7"));
        assertThat(off.onLogon("ANYONE", "FIXT.1.1", null, 34L))
                .isEqualTo(new LogonRefusal("APPLVERID_MISMATCH: expected=9 received=<absent>"));
        assertThat(off.onLogon("ANYONE", "FIX.4.4", null, 32L)).isEqualTo(LogonRefusal.silent());
    }

    @Test
    @DisplayName("T-0182: a session of another version than its dialect is refused, not given the default, until "
            + "a Logon of its version")
    void aSessionOfAnotherVersionIsRefusedUntilItsLogon() {
        OeSessionDialects d = dialects(PLUGINS, TestDialects.FIXT, Map.of("MAPPED", TestDialects.OTHER_44), true,
                BY_VERSION);
        String text = "SESSION_VERSION_MISMATCH: session uses FIX.4.4";
        assertThat(d.forSession(8L)).as("no binding").isSameAs(d.defaultDialect());

        assertThat(d.onAcquired(8L, "ANYONE", 25L, "FIX.4.4")).isEqualTo(text);
        assertThat(d.forSession(8L)).as("refused").isNull();
        assertThat(d.forSession(9L)).as("another session").isSameAs(d.defaultDialect());
        assertThat(d.onAcquired(8L, "MAPPED", 25L, "FIX.4.4")).as("a hand-over with no Logon").isEqualTo(text);
        assertThat(d.forSession(8L)).isNull();
        assertThat(d.onLogonWithoutAcquisition(8L, "MAPPED", 25L, "FIX.4.4")).as("no record").isNull();
        assertThat(d.forSession(8L)).isNull();

        assertThat(d.onLogon("MAPPED", "FIX.4.4", null, 26L)).isNull();
        assertThat(d.onLogonWithoutAcquisition(8L, "MAPPED", 26L, "FIX.4.4")).isNull();
        assertThat(d.forSession(8L)).isSameAs(d.byFormatId(TestDialects.OTHER_44));
    }

    @Test
    @DisplayName("T-0182: a Logon record or kept binding of another version refuses the session, and a default "
            + "Logon ends a refusal")
    void everyBindPathChecksTheVersion() {
        OeSessionDialects d = dialects(PLUGINS, TestDialects.FIXT, Map.of("MAPPED", TestDialects.OTHER_44), true,
                BY_VERSION);
        d.onLogon("ANYONE", "FIXT.1.1", "9", 40L);
        assertThat(d.onAcquired(1L, "ANYONE", 40L, "FIX.4.4")).as("a record").isNotNull();
        assertThat(d.forSession(1L)).isNull();
        d.onLogon("ANYONE", "FIXT.1.1", "9", 41L);
        assertThat(d.onAcquired(1L, "ANYONE", 41L, "FIXT.1.1")).isNull();
        assertThat(d.forSession(1L)).as("the default, which is no entry").isSameAs(d.defaultDialect());

        assertThat(d.onAcquired(2L, "MAPPED", 42L, "FIX.4.4")).isNull();
        assertThat(d.onAcquired(2L, "MAPPED", 42L, "FIXT.1.1")).as("a kept binding")
                .isEqualTo("SESSION_VERSION_MISMATCH: session uses FIXT.1.1");
        d.onLogon("ANYONE", "FIXT.1.1", "9", 43L);
        assertThat(d.onLogonWithoutAcquisition(3L, "ANYONE", 43L, "")).as("a key with no version")
                .isEqualTo("SESSION_VERSION_MISMATCH: session uses ");
        assertThat(d.forSession(3L)).isNull();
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

        mapped.onLogonWithoutAcquisition(9L, "MAPPED", 27L, "FIX.4.4");
        d.onLogonWithoutAcquisition(9L, "ANYONE", 28L, "FIX.4.4");

        assertThat(mapped.forSession(9L).formatId()).isEqualTo(TestDialects.OTHER_44);
        assertThat(d.forSession(9L).formatId()).as("a reset while connected: no record, kept")
                .isEqualTo(TestDialects.STANDARD);
        assertThat(mapped.boundSessions()).isOne();
        // Back to the default: the other dialect's entry is replaced, not left.
        mapped.onLogon("ANYONE", "FIX.4.4", null, 29L);
        mapped.onLogonWithoutAcquisition(9L, "ANYONE", 29L, "FIX.4.4");
        assertThat(mapped.forSession(9L)).isSameAs(mapped.defaultDialect());
    }

    @Test
    @DisplayName("a default dialect with no session dictionary, or no plugin, is refused")
    void aDefaultWithNoSessionDictionaryOrNoPluginIsRefused() {
        assertThatThrownBy(() -> new OeSessionDialects(PLUGINS, TestDialects.FIXT, null, false, FIX44_ONLY,
                new Fix44OeStandardPlugin()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("FIXT.1.1");
        assertThatThrownBy(() -> new OeSessionDialects(PLUGINS, "missing", null, false, FIX44_ONLY,
                new Fix44OeStandardPlugin()))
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

    @Test
    @DisplayName("T-0182: drop copy has its own FIX 4.4 dialect, whatever the default is, and no Logon can have it")
    void dropCopyHasItsOwnDialect() {
        OeSessionDialects d = dialects(List.of(TestDialects.fixt()), TestDialects.FIXT, Map.of(), true, BY_VERSION);

        assertThat(d.defaultDialect().isFixt()).isTrue();
        assertThat(d.dropCopyDialect().beginString()).isEqualTo("FIX.4.4");
        assertThat(d.byFormatId(TestDialects.STANDARD)).isNull();
        assertThat(d.formatIds()).containsExactly(TestDialects.FIXT);
        assertThat(d.beginStrings()).containsExactly("FIXT.1.1");
        assertThat(d.maxBodyBytes()).isGreaterThanOrEqualTo(d.dropCopyDialect().bodyCapacity());
        assertThat(d.onLogon("ANYONE", "FIX.4.4", null, 1L)).isNotNull();
    }
}

/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.SessionIdStrategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0182 (Feature 040 §6.2): who fails the check of moved participants, and its exact texts.
@Tag("unit")
class MovedParticipantCheckTest {

    private static final String V44 = "FIX.4.4";
    private static final String VT = "FIXT.1.1";
    private static final String FIX44 = "fix.4.4.oe.standard";
    private static final String SP2 = "fix.5.0sp2.oe.standard";
    private static final OeSessionSetup BY_VERSION = OeSessionSetup.byVersion(V44);

    /// `SP2` is mapped to SP2, and everyone else has FIX 4.4.
    private final OeSessionDialects dialects = dialects(FIX44, true, BY_VERSION);

    @Test
    @DisplayName("a participant moved either way with open orders stops the start, in exactly these words")
    void aParticipantMovedEitherWayStopsTheStart() {
        assertThatThrownBy(() -> require(orders("SP2", 2), List.of(key("SP2", V44)), dialects))
                .isInstanceOf(IllegalStateException.class).hasMessage(refusal("SP2", 2, V44, VT));
        assertThatThrownBy(() -> require(orders("BACK", 1), List.of(key("BACK", VT)), dialects))
                .hasMessage(refusal("BACK", 1, VT, V44));
    }

    @Test
    @DisplayName("a change of the default dialect moves everyone with no mapping, with negotiation off too, and each "
            + "is named")
    void aChangeOfTheDefaultMovesEveryoneWithNoMapping() {
        SortedMap<String, SortedSet<Long>> open = orders("A", 1);
        open.putAll(orders("B", 3));
        List<CompositeKey> saved = List.of(key("B", V44), key("A", V44), key("C", V44));
        for (final boolean negotiation : new boolean[] {true, false}) {
            assertThatThrownBy(() -> require(open, saved, dialects(SP2, negotiation, BY_VERSION)))
                    .hasMessage(refusal("A", 1, V44, VT) + "\n" + refusal("B", 3, V44, VT));
        }
    }

    @Test
    @DisplayName("these pass: a current session, no session, no open orders, another venue's session, FIXP")
    void thesePass() {
        assertPasses(orders("SP2", 1), List.of(key("SP2", V44), key("SP2", VT)));
        assertPasses(orders("ANYONE", 1), List.of(key("ANYONE", V44)));
        assertPasses(orders("SP2", 1), List.of());
        assertPasses(orders("SP2", 1), List.of(key("SP22", V44)));
        assertPasses(new TreeMap<>(), List.of(key("SP2", V44)));
        assertPasses(orders("SP2", 1), List.of(Objects.requireNonNull(BY_VERSION.newKeyStrategy()
                .onInitiateLogon("OTHERVENUE", null, V44, "SP2", null, null))));
        assertThatCode(() -> MovedParticipantCheck.require(orders("SP2", 1), List.of(key("SP2", V44)), "VENUE",
                dialects, "SP2"::equals)).as("now configured for FIXP").doesNotThrowAnyException();
    }

    @Test
    @DisplayName("with replication, or a mapping that cannot be bound, nobody has been moved")
    void withReplicationNobodyHasBeenMoved() {
        CompositeKey artios = SessionIdStrategy.senderAndTarget().onInitiateLogon("VENUE", null, null, "SP2", null,
                null);
        OeSessionDialects replicated = dialects(FIX44, true, OeSessionSetup.oneVersion(V44));
        assertThatCode(() -> require(orders("SP2", 1), List.of(artios), replicated)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("the ERROR lists up to 20 order ids, and says how many more there are")
    void theErrorListsUpTo20OrderIds() {
        String twenty = LongStream.rangeClosed(1, 20).mapToObj(String::valueOf).collect(Collectors.joining(", "));
        assertThat(errors(orders("SP2", 1))).containsExactly(
                "Move check: SP2 has 1 open order(s). Order ids: 1.");
        assertThat(errors(orders("SP2", 20))).containsExactly(
                "Move check: SP2 has 20 open order(s). Order ids: " + twenty + ".");
        assertThat(errors(orders("SP2", 21))).containsExactly(
                "Move check: SP2 has 21 open order(s). Order ids: " + twenty + ". 1 more not listed.");
    }

    private void assertPasses(final SortedMap<String, SortedSet<Long>> open, final List<CompositeKey> saved) {
        assertThatCode(() -> require(open, saved, dialects)).doesNotThrowAnyException();
    }

    private static void require(final SortedMap<String, SortedSet<Long>> open, final List<CompositeKey> saved,
            final OeSessionDialects dialects) {
        MovedParticipantCheck.require(open, saved, "VENUE", dialects, compId -> false);
    }

    private static String refusal(final String compId, final int open, final String old, final String current) {
        return "Start-up refused. " + compId + " has " + open + " open order(s) and a saved " + old
                + " order-entry session, but none for " + current + ". Reports made before its first Logon could be"
                + " lost. Change its dialect, or the default dialect, back to " + old + " and restart. Before moving"
                + " it again, close its orders and wait until the venue has reported that they are closed.";
    }

    private static SortedMap<String, SortedSet<Long>> orders(final String compId, final int count) {
        SortedMap<String, SortedSet<Long>> open = new TreeMap<>();
        open.put(compId, LongStream.rangeClosed(1, count).boxed().collect(Collectors.toCollection(TreeSet::new)));
        return open;
    }

    private static CompositeKey key(final String compId, final String version) {
        return Objects.requireNonNull(BY_VERSION.newKeyStrategy()
                .onInitiateLogon("VENUE", null, version, compId, null, null));
    }

    private static OeSessionDialects dialects(final String defaultId, final boolean negotiation,
            final OeSessionSetup setup) {
        List<OeFixFormatPlugin> plugins = List.of(new Fix44OeStandardPlugin(), new Fix50Sp2OeStandardPlugin());
        SessionDialectResolver resolver = new SessionDialectResolver(Map.of("SP2", SP2), id -> plugins.stream()
                .map(OeFixFormatPlugin::manifest).filter(m -> m.formatId().equals(id)).findFirst()
                .map(DialectIdentity::of), defaultId);
        return new OeSessionDialects(plugins, defaultId, resolver, negotiation, setup,
                new Fix44OeStandardPlugin());
    }

    private List<String> errors(final SortedMap<String, SortedSet<Long>> open) {
        Logger logger = (Logger) LoggerFactory.getLogger(MovedParticipantCheck.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThatThrownBy(() -> require(open, List.of(key("SP2", V44)), dialects))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            logger.detachAppender(appender);
        }
        return new ArrayList<>(appender.list.stream().filter(e -> e.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage).toList());
    }
}

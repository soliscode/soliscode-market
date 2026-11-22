/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.refdata.RfqDealerBoundsCheck;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Integration test for the primary-side `CommandLogInstrumentService` and
/// the relay-side `InstrumentBroadcastTailer`. A real `AdminBroadcastChannel`
/// over a JUnit `@TempDir` carries the records; the tailer drains them into a
/// second `InMemoryInstrumentService` overlay. Models
/// `MembershipBroadcastTailerTest`. Feature 031 Phase 5.
@Tag("unit")
class CommandLogInstrumentServiceTest {

    private static final Principal VENUE =
            new Principal("admin", Set.of("VENUE_OPERATOR"), "test:admin");

    private static NewInstrumentRequest req(final int id, final String symbol) {
        return new NewInstrumentRequest(id, symbol, 100L, 0L, 0L, 1L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, null);
    }

    private static ObjectMapper mapper() {
        // Mirror Spring Boot's auto-configured mapper: record deserialization
        // (parameter names are built into Jackson 3) and unknown-property tolerance (the
        // serialized `InstrumentConfigOverrides` carries a derived `empty`
        // getter with no matching constructor field).
        return JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
    }

    private static int drainInto(final AdminBroadcastChannel reader,
                                 final InstrumentBroadcastTailer tailer) {
        int drained = 0;
        while (reader.poll(tailer::dispatch)) {
            drained++;
        }
        return drained;
    }

    // ------------------------------------------------------------------
    // Create — publishes one frame, relay resolves by id and symbol
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create instrument publishes one frame relay resolves by id and symbol")
    void createInstrumentPublishesOneFrameRelayResolvesByIdAndSymbol(
            final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            InMemoryInstrumentService primaryInner = new InMemoryInstrumentService();
            CommandLogInstrumentService primary =
                    new CommandLogInstrumentService(primaryInner, writer, mapper);

            Instrument created = primary.createInstrument(req(7, "AAPL"), VENUE, "list").get();
            assertThat(created.id()).isEqualTo(7);
            assertThat(primaryInner.findInstrument(7)).isPresent();

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            InstrumentBroadcastTailer tailer = new InstrumentBroadcastTailer(relay, mapper);

            assertThat(drainInto(reader, tailer)).isEqualTo(1);
            assertThat(relay.findInstrument(7)).isPresent();
            assertThat(relay.findInstrumentBySymbol("AAPL")).isPresent()
                    .get().extracting(Instrument::id).isEqualTo(7);
            assertThat(relay.resolveInstrumentId("AAPL")).isEqualTo(7);
        }
    }

    /// T-0311: an instrument's dealers-per-request bounds go in its broadcast form (and so in
    /// `instrument_json`), and the primary checks them before it publishes.
    @Test
    @DisplayName("dealers per request bounds propagate to relay and are checked before publishing")
    void dealersPerRequestBoundsPropagateToRelayAndAreCheckedBeforePublishing(
            final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {
            InMemoryInstrumentService primaryInner = new InMemoryInstrumentService();
            InMemoryInstrumentGroupService groups = new InMemoryInstrumentGroupService();
            primaryInner.setRfqDealerBoundsCheck(new RfqDealerBoundsCheck(primaryInner::allInstruments,
                    groups.catalog(), new InstrumentEffectiveConfigResolver(id -> null, groups.catalog(),
                            venueDefaults()).venueDefaults(), 10));
            CommandLogInstrumentService primary = new CommandLogInstrumentService(primaryInner, writer, mapper);
            InstrumentConfigOverrides bounds = new InstrumentConfigOverrides(null, null, null, null, null, null,
                    null, null, null, null, null, 2, 6);
            primary.createInstrument(new NewInstrumentRequest(5, "UST", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L,
                    0L, false, null, 0, 0L, null, null, bounds), VENUE, "list").get();
            assertThatThrownBy(() -> primary.createInstrument(new NewInstrumentRequest(6, "BAD", 100L, 0L, 0L, 1L,
                    0L, TradingMode.RFQ, 1L, 0L, false, null, 0, 0L, null, null,
                    new InstrumentConfigOverrides(null, null, null, null, null, null, null, null, null, null, null,
                            null, 11)), VENUE, "list").get())
                    .hasMessageContaining("Instrument 6 (BAD): rfq dealers-per-request max 11 is above "
                            + "market.rfq.max-dealers (10)");

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            assertThat(drainInto(reader, new InstrumentBroadcastTailer(relay, mapper))).isEqualTo(1);
            assertThat(relay.findInstrument(5).orElseThrow().configOverrides()).isEqualTo(bounds);
        }
    }

    /// T-0314: an instrument's dealer-feedback level goes in its broadcast form (and so in
    /// `instrument_json`), and a form written before T-0314 reads back with none.
    @Test
    @DisplayName("dealer feedback level propagates to relay")
    void dealerFeedbackLevelPropagatesToRelay(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {
            CommandLogInstrumentService primary =
                    new CommandLogInstrumentService(new InMemoryInstrumentService(), writer, mapper);
            InstrumentConfigOverrides feedback = new InstrumentConfigOverrides(null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, RfqDealerFeedback.BEST);
            primary.createInstrument(new NewInstrumentRequest(5, "UST", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L,
                    0L, false, null, 0, 0L, null, null, feedback), VENUE, "list").get();

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            assertThat(drainInto(reader, new InstrumentBroadcastTailer(relay, mapper))).isEqualTo(1);
            assertThat(relay.findInstrument(5).orElseThrow().configOverrides()).isEqualTo(feedback);

            String json = mapper.writeValueAsString(feedback).replace(",\"rfqDealerFeedback\":\"BEST\"", "");
            assertThat(json).doesNotContain("rfqDealerFeedback");
            assertThat(mapper.readValue(json, InstrumentConfigOverrides.class).rfqDealerFeedback()).isNull();
        }
    }

    /// T-0312: an instrument's size disclosure goes in its broadcast form (and so in `instrument_json`), and a
    /// form written before T-0312 reads back with none.
    @Test
    @DisplayName("size disclosure propagates to relay")
    void sizeDisclosurePropagatesToRelay(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {
            CommandLogInstrumentService primary =
                    new CommandLogInstrumentService(new InMemoryInstrumentService(), writer, mapper);
            InstrumentConfigOverrides hidden = new InstrumentConfigOverrides(null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, Boolean.FALSE);
            primary.createInstrument(new NewInstrumentRequest(5, "UST", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L,
                    0L, false, null, 0, 0L, null, null, hidden), VENUE, "list").get();

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            assertThat(drainInto(reader, new InstrumentBroadcastTailer(relay, mapper))).isEqualTo(1);
            assertThat(relay.findInstrument(5).orElseThrow().configOverrides()).isEqualTo(hidden);

            String json = mapper.writeValueAsString(hidden).replace(",\"rfqShowSizeToDealers\":false", "");
            assertThat(json).doesNotContain("rfqShowSizeToDealers");
            assertThat(mapper.readValue(json, InstrumentConfigOverrides.class).rfqShowSizeToDealers()).isNull();
        }
    }

    /// T-0358: an instrument's minimum quote size goes in its broadcast form (and so in `instrument_json`),
    /// and a form written before T-0358 reads back with none.
    @Test
    @DisplayName("minimum quote size propagates to relay")
    void minimumQuoteSizePropagatesToRelay(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {
            CommandLogInstrumentService primary =
                    new CommandLogInstrumentService(new InMemoryInstrumentService(), writer, mapper);
            InstrumentConfigOverrides minimum = new InstrumentConfigOverrides(null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, 300L);
            primary.createInstrument(new NewInstrumentRequest(5, "UST", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L,
                    0L, false, null, 0, 0L, null, null, minimum), VENUE, "list").get();

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            assertThat(drainInto(reader, new InstrumentBroadcastTailer(relay, mapper))).isEqualTo(1);
            assertThat(relay.findInstrument(5).orElseThrow().configOverrides()).isEqualTo(minimum);

            String json = mapper.writeValueAsString(minimum).replace(",\"rfqMinQuoteSize\":300", "");
            assertThat(json).doesNotContain("rfqMinQuoteSize");
            assertThat(mapper.readValue(json, InstrumentConfigOverrides.class).rfqMinQuoteSize()).isNull();
        }
    }

    /// T-0361: an instrument's quote life goes in its broadcast form (and so in `instrument_json`), and a form
    /// written before T-0361 reads back with none.
    @Test
    @DisplayName("quote life propagates to relay")
    void quoteLifePropagatesToRelay(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {
            CommandLogInstrumentService primary =
                    new CommandLogInstrumentService(new InMemoryInstrumentService(), writer, mapper);
            InstrumentConfigOverrides life = new InstrumentConfigOverrides(null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, RfqQuoteLife.END_AT_CLOSE);
            primary.createInstrument(new NewInstrumentRequest(5, "UST", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L,
                    0L, false, null, 0, 0L, null, null, life), VENUE, "list").get();

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            assertThat(drainInto(reader, new InstrumentBroadcastTailer(relay, mapper))).isEqualTo(1);
            assertThat(relay.findInstrument(5).orElseThrow().configOverrides()).isEqualTo(life);

            String json = mapper.writeValueAsString(life).replace(",\"rfqQuoteLife\":\"END_AT_CLOSE\"", "");
            assertThat(json).doesNotContain("rfqQuoteLife");
            assertThat(mapper.readValue(json, InstrumentConfigOverrides.class).rfqQuoteLife()).isNull();
        }
    }

    /// T-0313: an instrument's disclosure model and anonymous minimum go in its broadcast form (and so in
    /// `instrument_json`), the primary checks them before it publishes, and a form written before
    /// T-0313 reads back with neither.
    @Test
    @DisplayName("disclosure model and anonymous minimum propagate to relay and are checked before publishing")
    void disclosureModelAndAnonymousMinimumPropagateToRelayAndAreCheckedBeforePublishing(
            final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {
            InMemoryInstrumentService primaryInner = new InMemoryInstrumentService();
            InMemoryInstrumentGroupService groups = new InMemoryInstrumentGroupService();
            primaryInner.setRfqDealerBoundsCheck(new RfqDealerBoundsCheck(primaryInner::allInstruments,
                    groups.catalog(), new InstrumentEffectiveConfigResolver(id -> null, groups.catalog(),
                            venueDefaults()).venueDefaults(), 10));
            CommandLogInstrumentService primary = new CommandLogInstrumentService(primaryInner, writer, mapper);
            InstrumentConfigOverrides disclosure = new InstrumentConfigOverrides(null, null, null, null, null, null,
                    null, null, null, null, null, null, 6, RfqDisclosure.POST_TRADE, 3);
            primary.createInstrument(new NewInstrumentRequest(5, "UST", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L,
                    0L, false, null, 0, 0L, null, null, disclosure), VENUE, "list").get();
            assertThatThrownBy(() -> primary.createInstrument(new NewInstrumentRequest(6, "BAD", 100L, 0L, 0L, 1L,
                    0L, TradingMode.RFQ, 1L, 0L, false, null, 0, 0L, null, null,
                    new InstrumentConfigOverrides(null, null, null, null, null, null, null, null, null, null, null,
                            null, 6, null, 11)), VENUE, "list").get())
                    .hasMessageContaining("Instrument 6 (BAD): rfq anonymization min-dealers 11 is above "
                            + "market.rfq.max-dealers (10)");

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            assertThat(drainInto(reader, new InstrumentBroadcastTailer(relay, mapper))).isEqualTo(1);
            assertThat(relay.findInstrument(5).orElseThrow().configOverrides()).isEqualTo(disclosure);

            String json = mapper.writeValueAsString(disclosure).replace(",\"rfqDisclosure\":\"POST_TRADE\"", "")
                    .replace(",\"rfqAnonymousMinDealers\":3", "");
            assertThat(json).doesNotContain("rfqDisclosure").doesNotContain("rfqAnonymousMinDealers");
            InstrumentConfigOverrides old = mapper.readValue(json, InstrumentConfigOverrides.class);
            assertThat(old.rfqDisclosure()).isNull();
            assertThat(old.rfqAnonymousMinDealers()).isNull();
        }
    }

    private static InstrumentEffectiveConfigResolver.VenueDefaultsLookup venueDefaults() {
        return new InstrumentEffectiveConfigResolver.VenueDefaultsLookup() {
            @Override public @Nullable String tradingScheduleJson() { return null; }
            @Override public Duration rfqQuoteWindow() { return Duration.ofSeconds(15); }
            @Override public Set<String> rfqDealers() { return Set.of(); }
            @Override public @Nullable String priceBandJson() { return null; }
            @Override public RiskLimitsConfig riskLimits() { return RiskLimitsConfig.EMPTY; }
            @Override public Set<TradingMode> sessionTypeEligibility() { return Set.of(TradingMode.values()); }
            @Override public RfqWindowType rfqQuoteWindowType() { return RfqWindowType.TIMER; }
            @Override public int rfqMinDealers() { return 1; }
        };
    }

    @Test
    @DisplayName("create instrument fires relay listener")
    void createInstrumentFiresRelayListener(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);
            primary.createInstrument(req(11, "MSFT"), VENUE, "list").get();

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            AtomicReference<Instrument> heard = new AtomicReference<>();
            relay.onInstrumentCreated((i, by) -> heard.set(i));

            InstrumentBroadcastTailer tailer = new InstrumentBroadcastTailer(relay, mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(1);

            assertThat(java.util.Objects.requireNonNull(heard.get()).symbol()).isEqualTo("MSFT");
        }
    }

    // ------------------------------------------------------------------
    // Halt / Resume / Suspend / Unsuspend — flag propagates to relay
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt then resume propagates to relay")
    void haltThenResumePropagatesToRelay(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);
            primary.createInstrument(req(3, "IBM"), VENUE, "list").get();
            primary.haltInstrument(3, VENUE, "circuit").get();

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            InstrumentBroadcastTailer tailer = new InstrumentBroadcastTailer(relay, mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(2);
            assertThat(relay.findInstrument(3).orElseThrow().halted()).isTrue();

            primary.resumeInstrument(3, VENUE, "all-clear").get();
            assertThat(drainInto(reader, tailer)).isEqualTo(1);
            assertThat(relay.findInstrument(3).orElseThrow().halted()).isFalse();
        }
    }

    @Test
    @DisplayName("suspend then unsuspend propagates to relay")
    void suspendThenUnsuspendPropagatesToRelay(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);
            primary.createInstrument(req(4, "ORCL"), VENUE, "list").get();
            primary.suspendInstrument(4, VENUE, "review").get();

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            InstrumentBroadcastTailer tailer = new InstrumentBroadcastTailer(relay, mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(2);
            assertThat(relay.findInstrument(4).orElseThrow().suspended()).isTrue();

            primary.unsuspendInstrument(4, VENUE, "cleared").get();
            assertThat(drainInto(reader, tailer)).isEqualTo(1);
            assertThat(relay.findInstrument(4).orElseThrow().suspended()).isFalse();
        }
    }

    // ------------------------------------------------------------------
    // Idempotency — no frame published when state already matches
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt when already halted is no op and publishes nothing")
    void haltWhenAlreadyHaltedIsNoOpAndPublishesNothing(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);
            primary.createInstrument(req(5, "AMD"), VENUE, "list").get();
            primary.haltInstrument(5, VENUE, "first").get();

            // Drain the create + first-halt records.
            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            InstrumentBroadcastTailer tailer = new InstrumentBroadcastTailer(relay, mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(2);

            // Second halt on an already-halted instrument: completes null, no frame.
            assertThat(primary.haltInstrument(5, VENUE, "again").get()).isNull();
            assertThat(drainInto(reader, tailer)).isZero();
        }
    }

    @Test
    @DisplayName("resume when not halted is no op and publishes nothing")
    void resumeWhenNotHaltedIsNoOpAndPublishesNothing(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);
            primary.createInstrument(req(6, "INTC"), VENUE, "list").get();

            InstrumentBroadcastTailer tailer =
                    new InstrumentBroadcastTailer(new InMemoryInstrumentService(), mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(1); // create only

            assertThat(primary.resumeInstrument(6, VENUE, "noop").get()).isNull();
            assertThat(drainInto(reader, tailer)).isZero();
        }
    }

    @Test
    @DisplayName("suspend when already suspended is no op and publishes nothing")
    void suspendWhenAlreadySuspendedIsNoOpAndPublishesNothing(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);
            primary.createInstrument(req(8, "CSCO"), VENUE, "list").get();
            primary.suspendInstrument(8, VENUE, "first").get();

            InstrumentBroadcastTailer tailer =
                    new InstrumentBroadcastTailer(new InMemoryInstrumentService(), mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(2);

            assertThat(primary.suspendInstrument(8, VENUE, "again").get()).isNull();
            assertThat(drainInto(reader, tailer)).isZero();
        }
    }

    @Test
    @DisplayName("unsuspend when not suspended is no op and publishes nothing")
    void unsuspendWhenNotSuspendedIsNoOpAndPublishesNothing(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);
            primary.createInstrument(req(9, "NVDA"), VENUE, "list").get();

            InstrumentBroadcastTailer tailer =
                    new InstrumentBroadcastTailer(new InMemoryInstrumentService(), mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(1);

            assertThat(primary.unsuspendInstrument(9, VENUE, "noop").get()).isNull();
            assertThat(drainInto(reader, tailer)).isZero();
        }
    }

    // ------------------------------------------------------------------
    // Ingress reject — failing validate returns failedFuture, publishes nothing
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create instrument duplicate id rejects and publishes nothing")
    void createInstrumentDuplicateIdRejectsAndPublishesNothing(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);
            primary.createInstrument(req(10, "TSLA"), VENUE, "list").get();

            InstrumentBroadcastTailer tailer =
                    new InstrumentBroadcastTailer(new InMemoryInstrumentService(), mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(1);

            assertThatThrownBy(() -> primary.createInstrument(req(10, "DUP"), VENUE, "list").get())
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalArgumentException.class);
            // No frame published for the rejected create.
            assertThat(drainInto(reader, tailer)).isZero();
        }
    }

    @Test
    @DisplayName("halt unknown instrument rejects and publishes nothing")
    void haltUnknownInstrumentRejectsAndPublishesNothing(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);

            assertThatThrownBy(() -> primary.haltInstrument(999, VENUE, "ghost").get())
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalArgumentException.class);

            InstrumentBroadcastTailer tailer =
                    new InstrumentBroadcastTailer(new InMemoryInstrumentService(), mapper);
            assertThat(drainInto(reader, tailer)).isZero();
        }
    }

    // ------------------------------------------------------------------
    // Constructor null-arg guards
    // ------------------------------------------------------------------

    @Test
    @DisplayName("constructor null args throw illegal argument")
    void constructorNullArgsThrowIllegalArgument(final @TempDir Path dir) {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false)) {
            InMemoryInstrumentService inner = new InMemoryInstrumentService();

            assertThatThrownBy(() -> new CommandLogInstrumentService(null, writer, mapper))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new CommandLogInstrumentService(inner, null, mapper))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new CommandLogInstrumentService(inner, writer, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("tailer constructor null args throw illegal argument")
    void tailerConstructorNullArgsThrowIllegalArgument() {
        ObjectMapper mapper = mapper();
        InMemoryInstrumentService overlay = new InMemoryInstrumentService();

        assertThatThrownBy(() -> new InstrumentBroadcastTailer(null, mapper))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InstrumentBroadcastTailer(overlay, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------
    // InstrumentBroadcastTailer negative branches
    // ------------------------------------------------------------------

    @Test
    @DisplayName("tailer unrelated command type is no op")
    void tailerUnrelatedCommandTypeIsNoOp(final @TempDir Path dir) {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            // UPDATE_CONFIG_TYPED = 41 — outside the instrument command range.
            byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
            int len = AdminBroadcastFrame.encode(scratch, (byte) 41, 1L, 1L,
                    "admin", List.of("VENUE_OPERATOR"), "irrelevant",
                    List.of(new AdminBroadcastFrame.Entry(
                            "x", AdminBroadcastFrame.TypeTag.LONG,
                            AdminBroadcastFrame.encodeLong(5L))));
            writer.publish(scratch, 0, len);

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            InstrumentBroadcastTailer tailer = new InstrumentBroadcastTailer(relay, mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(1);
            assertThat(relay.allInstruments()).isEmpty();
        }
    }

    @Test
    @DisplayName("tailer wrong entry count is skipped")
    void tailerWrongEntryCountIsSkipped(final @TempDir Path dir) {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            // CREATE_INSTRUMENT (handled) but with two entries instead of one.
            byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
            int len = AdminBroadcastFrame.encode(scratch,
                    (byte) AdminCommandType.CREATE_INSTRUMENT.wireValue(), 1L, 1L,
                    "admin", List.of("VENUE_OPERATOR"), "two-entries",
                    List.of(
                            new AdminBroadcastFrame.Entry("1",
                                    AdminBroadcastFrame.TypeTag.ENTITY_JSON,
                                    AdminBroadcastFrame.encodeEntityJson("{\"id\":1}")),
                            new AdminBroadcastFrame.Entry("2",
                                    AdminBroadcastFrame.TypeTag.ENTITY_JSON,
                                    AdminBroadcastFrame.encodeEntityJson("{\"id\":2}"))));
            writer.publish(scratch, 0, len);

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            InstrumentBroadcastTailer tailer = new InstrumentBroadcastTailer(relay, mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(1);
            assertThat(relay.allInstruments()).isEmpty();
        }
    }

    @Test
    @DisplayName("tailer wrong type tag is skipped")
    void tailerWrongTypeTagIsSkipped(final @TempDir Path dir) {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            // CREATE_INSTRUMENT (handled) but the single entry is LONG, not ENTITY_JSON.
            byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
            int len = AdminBroadcastFrame.encode(scratch,
                    (byte) AdminCommandType.CREATE_INSTRUMENT.wireValue(), 1L, 1L,
                    "admin", List.of("VENUE_OPERATOR"), "wrong-tag",
                    List.of(new AdminBroadcastFrame.Entry("1",
                            AdminBroadcastFrame.TypeTag.LONG,
                            AdminBroadcastFrame.encodeLong(42L))));
            writer.publish(scratch, 0, len);

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            InstrumentBroadcastTailer tailer = new InstrumentBroadcastTailer(relay, mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(1);
            assertThat(relay.allInstruments()).isEmpty();
        }
    }

    @Test
    @DisplayName("tailer accept delegates to dispatch")
    void tailerAcceptDelegatesToDispatch(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);
            primary.createInstrument(req(21, "QCOM"), VENUE, "list").get();

            InMemoryInstrumentService relay = new InMemoryInstrumentService();
            InstrumentBroadcastTailer tailer = new InstrumentBroadcastTailer(relay, mapper);
            // Use the Consumer#accept entrypoint instead of dispatch.
            int drained = 0;
            while (reader.poll(tailer)) {
                drained++;
            }
            assertThat(drained).isEqualTo(1);
            assertThat(relay.findInstrument(21)).isPresent();
        }
    }

    // ------------------------------------------------------------------
    // Update — round-trips through the relay
    // ------------------------------------------------------------------

    @Test
    @DisplayName("reject future unwraps via join")
    void rejectFutureUnwrapsViaJoin(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = mapper();
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false)) {
            CommandLogInstrumentService primary = new CommandLogInstrumentService(
                    new InMemoryInstrumentService(), writer, mapper);
            primary.createInstrument(req(30, "BABA"), VENUE, "list").get();

            assertThatThrownBy(() -> primary.suspendInstrument(31, VENUE, "ghost").join())
                    .isInstanceOf(CompletionException.class)
                    .hasCauseInstanceOf(IllegalArgumentException.class);
        }
    }
}

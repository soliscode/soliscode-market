/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/// Integration test: a primary-side `CommandLogInstrumentGroupService`
/// publishes a group lifecycle command on a real `AdminBroadcastChannel`
/// (Chronicle Queue under a temp dir); a relay-side
/// `InstrumentGroupBroadcastTailer` polls the same channel and applies
/// the record to its own local `InMemoryInstrumentGroupService`. The two
/// processes must converge on the same group state.
@Tag("unit")
class InstrumentGroupBroadcastTailerTest {

    private static final Principal OPERATOR =
            new Principal("op", Set.of("VENUE_OPERATOR"), "test");

    @SuppressWarnings("NullAway")
    private Path queueDir;
    @SuppressWarnings("NullAway")
    private AdminBroadcastChannel writer;
    @SuppressWarnings("NullAway")
    private AdminBroadcastChannel reader;
    @SuppressWarnings("NullAway")
    private InMemoryInstrumentGroupService primaryInner;
    @SuppressWarnings("NullAway")
    private InMemoryInstrumentGroupService relayInner;
    @SuppressWarnings("NullAway")
    private CommandLogInstrumentGroupService primary;
    @SuppressWarnings("NullAway")
    private InstrumentGroupBroadcastTailer tailer;
    @SuppressWarnings("NullAway")
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() throws IOException {
        queueDir = Files.createTempDirectory("instrument-group-broadcast-");
        writer = new AdminBroadcastChannel(queueDir.toString(), false);
        reader = new AdminBroadcastChannel(queueDir.toString(), true);
        mapper = new ObjectMapper();

        primaryInner = new InMemoryInstrumentGroupService();
        relayInner = new InMemoryInstrumentGroupService();
        primary = new CommandLogInstrumentGroupService(primaryInner, writer, mapper);
        tailer = new InstrumentGroupBroadcastTailer(relayInner, mapper);
    }

    @AfterEach
    void tearDown() throws IOException {
        writer.close();
        reader.close();
        deleteRecursive(queueDir);
    }

    @Test
    @DisplayName("create group propagates to relay")
    void createGroupPropagatesToRelay() throws Exception {
        primary.createGroup(new NewGroupRequest(
                "G1", "Group 1", null, Duration.ofSeconds(30),
                Set.of("D1"), null, null, null), OPERATOR, "create").get();

        // Drain the channel into the tailer
        while (reader.poll(tailer)) { /* drain */ }

        assertThat(relayInner.findGroup("G1")).isPresent()
                .get()
                .satisfies(g -> {
                    assertThat(g.name()).isEqualTo("Group 1");
                    assertThat(g.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(30));
                    assertThat(g.rfqDealers()).containsExactly("D1");
                });
    }

    /// T-0311: a group's dealers-per-request bounds are part of its broadcast form.
    @Test
    @DisplayName("dealers per request bounds propagate to relay")
    void dealersPerRequestBoundsPropagateToRelay() throws Exception {
        primary.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null,
                null, null, 2, 6), OPERATOR, "create").get();
        primary.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.clear(), FieldOverride.set(7)), OPERATOR, "bounds").get();

        while (reader.poll(tailer)) { /* drain */ }

        InstrumentGroup relayed = relayInner.findGroup("G1").orElseThrow();
        assertThat(relayed.rfqDealersPerRequestMin()).isNull();
        assertThat(relayed.rfqDealersPerRequestMax()).isEqualTo(7);
        // A group written before T-0311 has neither field and reads back with none.
        String old = mapper.writeValueAsString(relayed).replace(",\"rfqDealersPerRequestMin\":null", "")
                .replace(",\"rfqDealersPerRequestMax\":7", "");
        assertThat(old).doesNotContain("rfqDealersPerRequest");
        InstrumentGroup read = mapper.readValue(old, InstrumentGroup.class);
        assertThat(read.rfqDealersPerRequestMax()).isNull();
        assertThat(read.name()).isEqualTo("G1");
    }

    /// T-0313: a group's disclosure model and anonymous minimum are part of its broadcast form.
    @Test
    @DisplayName("disclosure model and anonymous minimum propagate to relay")
    void disclosureModelAndAnonymousMinimumPropagateToRelay() throws Exception {
        primary.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null,
                null, null, null, null, RfqDisclosure.FULL_DISCLOSURE, 3), OPERATOR, "create").get();
        while (reader.poll(tailer)) { /* drain */ }
        InstrumentGroup created = relayInner.findGroup("G1").orElseThrow();
        assertThat(created.rfqDisclosure()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
        assertThat(created.rfqAnonymousMinDealers()).isEqualTo(3);

        primary.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(RfqDisclosure.POST_TRADE), FieldOverride.clear()), OPERATOR, "model").get();
        while (reader.poll(tailer)) { /* drain */ }

        InstrumentGroup relayed = relayInner.findGroup("G1").orElseThrow();
        assertThat(relayed.rfqDisclosure()).isEqualTo(RfqDisclosure.POST_TRADE);
        assertThat(relayed.rfqAnonymousMinDealers()).isNull();
        // A group written before T-0313 has neither field and reads back with none.
        String old = mapper.writeValueAsString(relayed).replace(",\"rfqDisclosure\":\"POST_TRADE\"", "")
                .replace(",\"rfqAnonymousMinDealers\":null", "");
        assertThat(old).doesNotContain("rfqDisclosure").doesNotContain("rfqAnonymousMinDealers");
        InstrumentGroup read = mapper.readValue(old, InstrumentGroup.class);
        assertThat(read.rfqDisclosure()).isNull();
        assertThat(read.rfqAnonymousMinDealers()).isNull();
        assertThat(read.name()).isEqualTo("G1");
    }

    /// T-0314: a group's dealer-feedback level is part of its broadcast form; a form written before
    /// T-0314 reads back with none.
    @Test
    @DisplayName("dealer feedback level propagates to relay")
    void dealerFeedbackLevelPropagatesToRelay() throws Exception {
        primary.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, RfqDealerFeedback.COVER), OPERATOR, "create").get();
        while (reader.poll(tailer)) { /* drain */ }
        assertThat(relayInner.findGroup("G1").orElseThrow().rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.COVER);

        primary.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.set(RfqDealerFeedback.NONE)), OPERATOR, "feedback").get();
        while (reader.poll(tailer)) { /* drain */ }

        InstrumentGroup relayed = relayInner.findGroup("G1").orElseThrow();
        assertThat(relayed.rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.NONE);
        String old = mapper.writeValueAsString(relayed).replace(",\"rfqDealerFeedback\":\"NONE\"", "");
        assertThat(old).doesNotContain("rfqDealerFeedback");
        InstrumentGroup read = mapper.readValue(old, InstrumentGroup.class);
        assertThat(read.rfqDealerFeedback()).isNull();
        assertThat(read.name()).isEqualTo("G1");
    }

    /// T-0312: a group's size disclosure is part of its broadcast form; a form written before T-0312 reads
    /// back with none.
    @Test
    @DisplayName("size disclosure propagates to relay")
    void sizeDisclosurePropagatesToRelay() throws Exception {
        primary.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, Boolean.FALSE), OPERATOR, "create").get();
        while (reader.poll(tailer)) { /* drain */ }
        assertThat(relayInner.findGroup("G1").orElseThrow().rfqShowSizeToDealers()).isFalse();

        primary.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(Boolean.TRUE)), OPERATOR, "size").get();
        while (reader.poll(tailer)) { /* drain */ }

        InstrumentGroup relayed = relayInner.findGroup("G1").orElseThrow();
        assertThat(relayed.rfqShowSizeToDealers()).isTrue();
        String old = mapper.writeValueAsString(relayed).replace(",\"rfqShowSizeToDealers\":true", "");
        assertThat(old).doesNotContain("rfqShowSizeToDealers");
        InstrumentGroup read = mapper.readValue(old, InstrumentGroup.class);
        assertThat(read.rfqShowSizeToDealers()).isNull();
        assertThat(read.name()).isEqualTo("G1");
    }

    /// T-0358: a group's minimum quote size is part of its broadcast form; a form written before T-0358 reads
    /// back with none.
    @Test
    @DisplayName("minimum quote size propagates to relay")
    void minimumQuoteSizePropagatesToRelay() throws Exception {
        primary.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, 120L), OPERATOR, "create").get();
        while (reader.poll(tailer)) { /* drain */ }
        assertThat(relayInner.findGroup("G1").orElseThrow().rfqMinQuoteSize()).isEqualTo(120L);

        primary.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(80L)), OPERATOR,
                "minimum").get();
        while (reader.poll(tailer)) { /* drain */ }

        InstrumentGroup relayed = relayInner.findGroup("G1").orElseThrow();
        assertThat(relayed.rfqMinQuoteSize()).isEqualTo(80L);
        String old = mapper.writeValueAsString(relayed).replace(",\"rfqMinQuoteSize\":80", "");
        assertThat(old).doesNotContain("rfqMinQuoteSize");
        InstrumentGroup read = mapper.readValue(old, InstrumentGroup.class);
        assertThat(read.rfqMinQuoteSize()).isNull();
        assertThat(read.name()).isEqualTo("G1");
    }

    /// T-0361: a group's quote life is part of its broadcast form; a form written before T-0361 reads back
    /// with none.
    @Test
    @DisplayName("quote life propagates to relay")
    void quoteLifePropagatesToRelay() throws Exception {
        primary.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, RfqQuoteLife.END_AT_CLOSE), OPERATOR,
                "create").get();
        while (reader.poll(tailer)) { /* drain */ }
        assertThat(relayInner.findGroup("G1").orElseThrow().rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);

        primary.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(RfqQuoteLife.PAST_CLOSE)), OPERATOR, "quote life").get();
        while (reader.poll(tailer)) { /* drain */ }

        InstrumentGroup relayed = relayInner.findGroup("G1").orElseThrow();
        assertThat(relayed.rfqQuoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);
        String old = mapper.writeValueAsString(relayed).replace(",\"rfqQuoteLife\":\"PAST_CLOSE\"", "");
        assertThat(old).doesNotContain("rfqQuoteLife");
        InstrumentGroup read = mapper.readValue(old, InstrumentGroup.class);
        assertThat(read.rfqQuoteLife()).isNull();
        assertThat(read.name()).isEqualTo("G1");
    }

    @Test
    @DisplayName("update group propagates to relay")
    void updateGroupPropagatesToRelay() throws Exception {
        primary.createGroup(new NewGroupRequest(
                "G1", "G1", null, Duration.ofSeconds(30), null, null, null, null),
                OPERATOR, "create").get();
        primary.updateGroup("G1", new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.set(Duration.ofSeconds(60)),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "bump").get();

        while (reader.poll(tailer)) { /* drain */ }

        assertThat(relayInner.findGroup("G1")).isPresent()
                .get()
                .extracting(InstrumentGroup::rfqQuoteWindow)
                .isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    @DisplayName("delete group propagates to relay")
    void deleteGroupPropagatesToRelay() throws Exception {
        primary.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "create").get();
        primary.deleteGroup("G1", OPERATOR, "remove").get();

        while (reader.poll(tailer)) { /* drain */ }

        assertThat(relayInner.findGroup("G1")).isEmpty();
    }

    @Test
    @DisplayName("replay from start converges with running peer")
    void replayFromStartConvergesWithRunningPeer() throws Exception {
        primary.createGroup(new NewGroupRequest(
                "G1", "G1", null, Duration.ofSeconds(30), null, null, null, null),
                OPERATOR, "create").get();
        primary.updateGroup("G1", new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.set(Duration.ofSeconds(45)),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "tweak").get();

        // A "fresh" relay starting from the beginning of the queue should
        // observe both records and converge to the post-update state.
        while (reader.poll(tailer)) { /* drain */ }

        assertThat(relayInner.findGroup("G1")).isPresent()
                .get()
                .extracting(InstrumentGroup::rfqQuoteWindow)
                .isEqualTo(Duration.ofSeconds(45));
    }

    @Test
    void tailerSkipsCommandTypesOutsideHandledRange() throws Exception {
        // Publish a Phase 5 instrument record (commandType 60, CREATE_INSTRUMENT)
        // by hand and verify the group tailer ignores it.
        byte[] scratch = new byte[com.soliscode.market.transport.admin.AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = com.soliscode.market.transport.admin.AdminBroadcastFrame.encode(
                scratch,
                (byte) com.soliscode.market.api.AdminCommandType.CREATE_INSTRUMENT.wireValue(),
                1L, System.currentTimeMillis() * 1_000_000L,
                "op", java.util.List.of("VENUE_OPERATOR"), "test",
                java.util.List.of(new com.soliscode.market.transport.admin.AdminBroadcastFrame.Entry(
                        "1",
                        com.soliscode.market.transport.admin.AdminBroadcastFrame.TypeTag.ENTITY_JSON,
                        com.soliscode.market.transport.admin.AdminBroadcastFrame.encodeEntityJson(
                                "{\"id\":1,\"symbol\":\"AAPL\"}"))));
        writer.publish(scratch, 0, len);

        // Tailer must not throw and must leave the group registry in
        // its DEFAULT-only initial state.
        while (reader.poll(tailer)) { /* drain */ }

        assertThat(relayInner.allGroups()).hasSize(1); // DEFAULT only
        assertThat(relayInner.findGroup("DEFAULT")).isPresent();
    }

    @Test
    @DisplayName("replayed record fires listener with replay source")
    void replayedRecordFiresListenerWithReplaySource() throws Exception {
        AtomicReference<ChangeSource> source = new AtomicReference<>();
        relayInner.onGroupCreated((g, by, src) -> source.set(src));

        primary.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "create").get();

        while (reader.poll(tailer)) { /* drain */ }

        assertThat(source.get()).isEqualTo(ChangeSource.REPLAY);
    }

    private static void deleteRecursive(final Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        Files.walk(dir)
                .sorted(java.util.Comparator.reverseOrder())
                .forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (final IOException ignored) { /* best-effort cleanup */ }
                });
    }
}

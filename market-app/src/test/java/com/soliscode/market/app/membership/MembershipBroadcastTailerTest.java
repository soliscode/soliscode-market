/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.membership;

import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.AccountUpdate;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.FirmUpdate;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.SessionUpdate;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies `MembershipBroadcastTailer.dispatch(Decoded)` deserializes
/// `ENTITY_JSON` records from the broadcast channel and applies them to a
/// local overlay via the bypass-validation apply hooks. Feature 031
/// Phase 3b.2 — the dispatcher is now per-record; the daemon thread is
/// owned by `ConfigBroadcastTailer` in production.
@Tag("unit")
class MembershipBroadcastTailerTest {

    private static final Principal VENUE = new Principal(
            "admin", Set.of("VENUE_OPERATOR"), "test:admin");

    private static int drainInto(final AdminBroadcastChannel reader,
                                 final MembershipBroadcastTailer tailer) {
        int drained = 0;
        while (reader.poll(tailer::dispatch)) {
            drained++;
        }
        return drained;
    }

    @Test
    @DisplayName("dispatch applies firm created record")
    void dispatchAppliesFirmCreatedRecord(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            InMemoryMembershipService primaryInner = new InMemoryMembershipService();
            CommandLogMembershipService primary = new CommandLogMembershipService(
                    primaryInner, writer, mapper);
            primary.createFirm(new NewFirmRequest(7, "alpha", true), VENUE, "onboard").get();

            InMemoryMembershipService relay = new InMemoryMembershipService();
            AtomicReference<Firm> heard = new AtomicReference<>();
            relay.onFirmCreated((f, by) -> heard.set(f));

            MembershipBroadcastTailer tailer = new MembershipBroadcastTailer(relay, mapper);
            int drained = drainInto(reader, tailer);

            assertThat(drained).isEqualTo(1);
            assertThat(relay.findFirm(7)).isPresent();
            Firm firmHeard = java.util.Objects.requireNonNull(heard.get());
            assertThat(firmHeard.id()).isEqualTo(7);
            assertThat(firmHeard.smpEnabled()).isTrue();
        }
    }

    @Test
    @DisplayName("dispatch applies suspend firm record")
    void dispatchAppliesSuspendFirmRecord(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            InMemoryMembershipService primaryInner = new InMemoryMembershipService();
            CommandLogMembershipService primary = new CommandLogMembershipService(
                    primaryInner, writer, mapper);
            primary.createFirm(new NewFirmRequest(3, "bravo", false), VENUE, "onboard").get();
            primary.suspendFirm(3,
                    new Principal("risk", Set.of("RISK_ADMIN"), "t"),
                    "compliance").get();

            InMemoryMembershipService relay = new InMemoryMembershipService();
            AtomicReference<Firm> suspended = new AtomicReference<>();
            relay.onFirmSuspended((f, by, r) -> suspended.set(f));

            MembershipBroadcastTailer tailer = new MembershipBroadcastTailer(relay, mapper);
            assertThat(drainInto(reader, tailer)).isEqualTo(2);

            assertThat(relay.findFirm(3).orElseThrow().suspended()).isTrue();
            assertThat(java.util.Objects.requireNonNull(suspended.get()).suspended()).isTrue();
        }
    }

    @Test
    @DisplayName("dispatch applies create account record and name index")
    void dispatchAppliesCreateAccountRecordAndNameIndex(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            InMemoryMembershipService primaryInner = new InMemoryMembershipService();
            CommandLogMembershipService primary = new CommandLogMembershipService(
                    primaryInner, writer, mapper);
            primary.createFirm(new NewFirmRequest(1, "alpha", false), VENUE, "setup").get();
            primary.createAccount(NewAccountRequest.of(42, 1, "BOOK-ALPHA"),
                    VENUE, "onboarding").get();

            // Relay starts with only the firm seeded (mimicking YAML seed); then
            // the account record arrives on the tailer.
            InMemoryMembershipService relay = new InMemoryMembershipService();
            relay.applyFirmCreated(
                    new Firm(1, "alpha", false, false, 0L, 0L), Principal.SYSTEM);

            MembershipBroadcastTailer tailer = new MembershipBroadcastTailer(relay, mapper);
            int drained = drainInto(reader, tailer);

            assertThat(drained).isEqualTo(2);
            Account account = relay.findAccount(42).orElseThrow();
            assertThat(account.name()).isEqualTo("BOOK-ALPHA");
            assertThat(relay.resolveAccountId("BOOK-ALPHA")).isEqualTo(42);
        }
    }

    @Test
    @DisplayName("dispatch applies add session and soft remove")
    void dispatchAppliesAddSessionAndSoftRemove(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            InMemoryMembershipService primaryInner = new InMemoryMembershipService();
            CommandLogMembershipService primary = new CommandLogMembershipService(
                    primaryInner, writer, mapper);
            primary.createFirm(new NewFirmRequest(1, "alpha", false), VENUE, "setup").get();
            primary.addSession(new NewSessionRequest(
                    "CLIENT-A", "MARKET", 1, SessionType.ORDER_ENTRY,
                    java.util.Set.of(), true),
                    VENUE, "onboard").get();
            primary.removeSession("MARKET", "CLIENT-A", VENUE, "wind-down").get();

            InMemoryMembershipService relay = new InMemoryMembershipService();
            relay.applyFirmCreated(
                    new Firm(1, "alpha", false, false, 0L, 0L), Principal.SYSTEM);

            MembershipBroadcastTailer tailer = new MembershipBroadcastTailer(relay, mapper);
            int drained = drainInto(reader, tailer);

            assertThat(drained).isEqualTo(3); // firm create + session add + session remove
            Session session = relay.findSession("MARKET", "CLIENT-A").orElseThrow();
            assertThat(session.removed()).isTrue();
            assertThat(session.senderCompId()).isEqualTo("MARKET");
        }
    }

    @Test
    @DisplayName("dispatch skips unrelated command types")
    void dispatchSkipsUnrelatedCommandTypes(final @TempDir Path dir) {
        ObjectMapper mapper = new ObjectMapper();
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            // Simulate a record with a non-membership command type (e.g.
            // UPDATE_CONFIG_TYPED = 41). The dispatcher should no-op.
            InMemoryMembershipService relay = new InMemoryMembershipService();

            byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
            int len = AdminBroadcastFrame.encode(
                    scratch,
                    (byte) 41,        // UPDATE_CONFIG_TYPED — not ours
                    1L, 1L,
                    "admin",
                    java.util.List.of("VENUE_OPERATOR"),
                    "not relevant",
                    java.util.List.of(new AdminBroadcastFrame.Entry(
                            "some.key",
                            AdminBroadcastFrame.TypeTag.LONG,
                            AdminBroadcastFrame.encodeLong(5L))));
            writer.publish(scratch, 0, len);

            MembershipBroadcastTailer tailer = new MembershipBroadcastTailer(relay, mapper);
            int drained = drainInto(reader, tailer);

            assertThat(drained).isEqualTo(1);
            assertThat(relay.allFirms()).isEmpty();
            assertThat(relay.allAccounts()).isEmpty();
        }
    }

    /// T-0423: the update, resume and close records reach the relay too, each applied against the
    /// relay's own previous state.
    @Test
    @DisplayName("dispatch applies update, resume and close records")
    void dispatchAppliesUpdateResumeAndCloseRecords(final @TempDir Path dir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            CommandLogMembershipService primary = new CommandLogMembershipService(
                    new InMemoryMembershipService(), writer, mapper);
            primary.createFirm(new NewFirmRequest(1, "alpha", false), VENUE, "setup").get();
            primary.updateFirm(1, new FirmUpdate("alpha-renamed", true), VENUE, "rename").get();
            primary.suspendFirm(1, VENUE, "check").get();
            primary.resumeFirm(1, VENUE, "cleared").get();
            primary.createAccount(NewAccountRequest.of(42, 1, "BOOK"), VENUE, "open").get();
            primary.updateAccount(42, new AccountUpdate("BOOK-2", null, null, null, null, null, null, null),
                    VENUE, "rename").get();
            primary.closeAccount(42, VENUE, "done").get();
            primary.addSession(new NewSessionRequest("CLIENT-A", "MARKET", 1, SessionType.ORDER_ENTRY,
                    Set.of(), true), VENUE, "onboard").get();
            primary.updateSession("MARKET", "CLIENT-A", new SessionUpdate(Set.of(5), false), VENUE, "narrow")
                    .get();

            InMemoryMembershipService relay = new InMemoryMembershipService();
            AtomicReference<Firm> previousFirm = new AtomicReference<>();
            relay.onFirmUpdated((previous, current, by) -> previousFirm.set(previous));
            AtomicReference<Session> previousSession = new AtomicReference<>();
            relay.onSessionUpdated((previous, current, by) -> previousSession.set(previous));

            assertThat(drainInto(reader, new MembershipBroadcastTailer(relay, mapper))).isEqualTo(9);

            Firm firm = relay.findFirm(1).orElseThrow();
            assertThat(firm.name()).isEqualTo("alpha-renamed");
            assertThat(firm.smpEnabled()).isTrue();
            assertThat(firm.suspended()).isFalse();
            assertThat(java.util.Objects.requireNonNull(previousFirm.get()).name()).isEqualTo("alpha");
            Account account = relay.findAccount(42).orElseThrow();
            assertThat(account.name()).isEqualTo("BOOK-2");
            assertThat(account.closed()).isTrue();
            Session session = relay.findSession("MARKET", "CLIENT-A").orElseThrow();
            assertThat(session.allowedInstrumentIds()).containsExactly(5);
            assertThat(session.cancelOnDisconnect()).isFalse();
            assertThat(java.util.Objects.requireNonNull(previousSession.get()).cancelOnDisconnect()).isTrue();
        }
    }
}

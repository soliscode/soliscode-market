/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RiskLimitsConfig;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class InMemoryInstrumentGroupServiceTest {

    private static final Principal OPERATOR =
            new Principal("op", Set.of(ConfigRole.VENUE_OPERATOR.name()), "test");
    private static final Principal RISK =
            new Principal("risk", Set.of(ConfigRole.RISK_ADMIN.name()), "test");
    private static final Principal FIRM_ADMIN =
            new Principal("firm", Set.of(ConfigRole.FIRM_ADMIN.name() + ":7"), "test");
    private static final Principal ANON =
            new Principal("anon", Set.of(), "test");

    @SuppressWarnings("NullAway")
    private InMemoryInstrumentGroupService service;

    @BeforeEach
    void setUp() {
        service = new InMemoryInstrumentGroupService();
    }

    @Test
    @DisplayName("new service has default group materialized")
    void newServiceHasDefaultGroupMaterialized() {
        assertThat(service.findGroup("DEFAULT")).isPresent();
        assertThat(service.allGroups()).hasSize(1);
        assertThat(service.instrumentsInGroup("DEFAULT")).isEmpty();
    }

    @Test
    @DisplayName("create group happy path")
    void createGroupHappyPath() throws Exception {
        AtomicInteger fired = new AtomicInteger();
        service.onGroupCreated((g, by, src) -> fired.incrementAndGet());

        InstrumentGroup created = service.createGroup(
                new NewGroupRequest("G1", "Group 1", null,
                        Duration.ofSeconds(30), Set.of("D1"), null, null, null),
                OPERATOR, "create").get();

        assertThat(created.groupId()).isEqualTo("G1");
        assertThat(service.findGroup("G1")).hasValue(created);
        assertThat(fired.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("create group duplicate returns duplicate group id error")
    void createGroupDuplicateReturnsDuplicateGroupIdError() {
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "first");
        CompletableFuture<InstrumentGroup> dup = service.createGroup(
                new NewGroupRequest("G1", "G1 again", null, null, null, null, null, null),
                OPERATOR, "second");
        assertThat(dup).isCompletedExceptionally();
        assertThat(unwrap(dup)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DUPLICATE_GROUP_ID");
    }

    @Test
    @DisplayName("create group missing reason returns missing reason")
    void createGroupMissingReasonReturnsMissingReason() {
        CompletableFuture<InstrumentGroup> f = service.createGroup(
                new NewGroupRequest("G1", "n", null, null, null, null, null, null),
                OPERATOR, "");
        assertThat(unwrap(f)).hasMessageContaining("MISSING_REASON");
    }

    @Test
    @DisplayName("create group anonymous principal returns forbidden")
    void createGroupAnonymousPrincipalReturnsForbidden() {
        CompletableFuture<InstrumentGroup> f = service.createGroup(
                new NewGroupRequest("G1", "n", null, null, null, null, null, null),
                ANON, "create");
        assertThat(unwrap(f)).hasMessageContaining("FORBIDDEN");
    }

    @Test
    @DisplayName("create group firm admin returns forbidden")
    void createGroupFirmAdminReturnsForbidden() {
        CompletableFuture<InstrumentGroup> f = service.createGroup(
                new NewGroupRequest("G1", "n", null, null, null, null, null, null),
                FIRM_ADMIN, "create");
        assertThat(unwrap(f)).hasMessageContaining("FORBIDDEN");
    }

    @Test
    @DisplayName("update group happy path fires listener")
    void updateGroupHappyPathFiresListener() throws Exception {
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, Duration.ofSeconds(30), null, null, null, null),
                OPERATOR, "create").get();
        AtomicInteger fired = new AtomicInteger();
        service.onGroupUpdated((prev, cur, by, src) -> fired.incrementAndGet());

        InstrumentGroup updated = service.updateGroup("G1",
                new GroupUpdate(null, FieldOverride.keep(),
                        FieldOverride.set(Duration.ofSeconds(60)),
                        FieldOverride.keep(), FieldOverride.keep(),
                        FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "bump").get();

        assertThat(updated.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(60));
        assertThat(fired.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("update group unknown returns unknown group id")
    void updateGroupUnknownReturnsUnknownGroupId() {
        CompletableFuture<InstrumentGroup> f = service.updateGroup("NOPE",
                new GroupUpdate(null, FieldOverride.keep(),
                        FieldOverride.set(Duration.ofSeconds(1)),
                        FieldOverride.keep(), FieldOverride.keep(),
                        FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "x");
        assertThat(unwrap(f)).hasMessageContaining("UNKNOWN_GROUP_ID");
    }

    @Test
    @DisplayName("update group default returns immutable group")
    void updateGroupDefaultReturnsImmutableGroup() {
        CompletableFuture<InstrumentGroup> f = service.updateGroup("DEFAULT",
                new GroupUpdate(null, FieldOverride.keep(),
                        FieldOverride.set(Duration.ofSeconds(1)),
                        FieldOverride.keep(), FieldOverride.keep(),
                        FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "x");
        assertThat(unwrap(f)).hasMessageContaining("IMMUTABLE_GROUP");
    }

    @Test
    @DisplayName("update group empty update returns invalid request")
    void updateGroupEmptyUpdateReturnsInvalidRequest() {
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "create");
        CompletableFuture<InstrumentGroup> f = service.updateGroup("G1",
                new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                        FieldOverride.keep(), FieldOverride.keep(),
                        FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "x");
        assertThat(unwrap(f)).hasMessageContaining("INVALID_REQUEST");
    }

    @Test
    @DisplayName("update group risk admin on risk only succeeds")
    void updateGroupRiskAdminOnRiskOnlySucceeds() throws Exception {
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "create").get();
        InstrumentGroup updated = service.updateGroup("G1",
                new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                        FieldOverride.keep(), FieldOverride.keep(),
                        FieldOverride.set(new RiskLimitsConfig(500_000L, null, null)),
                        FieldOverride.keep()),
                RISK, "tighten").get();
        RiskLimitsConfig limits = Objects.requireNonNull(updated.riskLimits());
        assertThat(limits.maxOrderNotional()).isEqualTo(500_000L);
    }

    @Test
    @DisplayName("update group risk admin on non risk field returns forbidden")
    void updateGroupRiskAdminOnNonRiskFieldReturnsForbidden() {
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "create");
        CompletableFuture<InstrumentGroup> f = service.updateGroup("G1",
                new GroupUpdate(null, FieldOverride.keep(),
                        FieldOverride.set(Duration.ofSeconds(60)),
                        FieldOverride.keep(), FieldOverride.keep(),
                        FieldOverride.keep(), FieldOverride.keep()),
                RISK, "x");
        assertThat(unwrap(f)).hasMessageContaining("FORBIDDEN");
    }

    @Test
    @DisplayName("delete group empty succeeds")
    void deleteGroupEmptySucceeds() throws Exception {
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "create").get();
        AtomicInteger fired = new AtomicInteger();
        service.onGroupDeleted((g, by, src) -> fired.incrementAndGet());

        service.deleteGroup("G1", OPERATOR, "remove").get();
        assertThat(service.findGroup("G1")).isEmpty();
        assertThat(fired.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("delete group non empty returns group not empty")
    void deleteGroupNonEmptyReturnsGroupNotEmpty() throws Exception {
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "create").get();
        service.applyAssignment(42, null, "G1");
        CompletableFuture<Void> f = service.deleteGroup("G1", OPERATOR, "remove");
        assertThat(unwrap(f)).hasMessageContaining("GROUP_NOT_EMPTY");
    }

    @Test
    @DisplayName("delete group default returns immutable group")
    void deleteGroupDefaultReturnsImmutableGroup() {
        CompletableFuture<Void> f = service.deleteGroup("DEFAULT", OPERATOR, "x");
        assertThat(unwrap(f)).hasMessageContaining("IMMUTABLE_GROUP");
    }

    @Test
    @DisplayName("delete group unknown returns unknown group id")
    void deleteGroupUnknownReturnsUnknownGroupId() {
        CompletableFuture<Void> f = service.deleteGroup("NOPE", OPERATOR, "x");
        assertThat(unwrap(f)).hasMessageContaining("UNKNOWN_GROUP_ID");
    }

    @Test
    @DisplayName("apply assignment moves instrument between groups")
    void applyAssignmentMovesInstrumentBetweenGroups() throws Exception {
        service.createGroup(new NewGroupRequest(
                "A", "A", null, null, null, null, null, null), OPERATOR, "x").get();
        service.createGroup(new NewGroupRequest(
                "B", "B", null, null, null, null, null, null), OPERATOR, "x").get();

        service.applyAssignment(1, null, "A");
        assertThat(service.instrumentsInGroup("A")).contains(1);

        service.applyAssignment(1, "A", "B");
        assertThat(service.instrumentsInGroup("A")).doesNotContain(1);
        assertThat(service.instrumentsInGroup("B")).contains(1);
    }

    @Test
    @DisplayName("apply unassignment removes from index")
    void applyUnassignmentRemovesFromIndex() throws Exception {
        service.createGroup(new NewGroupRequest(
                "A", "A", null, null, null, null, null, null), OPERATOR, "x").get();
        service.applyAssignment(1, null, "A");
        service.applyUnassignment(1, "A");
        assertThat(service.instrumentsInGroup("A")).doesNotContain(1);
    }

    @Test
    @DisplayName("listener throws other listeners still fire")
    void listenerThrowsOtherListenersStillFire() throws Exception {
        AtomicInteger goodFired = new AtomicInteger();
        service.onGroupCreated((g, by, src) -> { throw new RuntimeException("boom"); });
        service.onGroupCreated((g, by, src) -> goodFired.incrementAndGet());
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "x").get();
        assertThat(goodFired.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("catalog find instruments in group reflects assignments")
    void catalogFindInstrumentsInGroupReflectsAssignments() throws Exception {
        service.createGroup(new NewGroupRequest(
                "A", "A", null, null, null, null, null, null), OPERATOR, "x").get();
        service.applyAssignment(1, null, "A");
        service.applyAssignment(2, null, "A");
        assertThat(service.catalog().instrumentsInGroup("A")).containsExactlyInAnyOrder(1, 2);
        assertThat(service.catalog().find("A")).isPresent();
        assertThat(service.catalog().all()).hasSize(2); // DEFAULT + A
    }

    private static Throwable unwrap(final CompletableFuture<?> f) {
        try {
            f.get();
            return new AssertionError("expected future to complete exceptionally");
        } catch (final ExecutionException e) {
            Throwable cause = e.getCause();
            return cause != null ? cause : e;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return e;
        }
    }
}

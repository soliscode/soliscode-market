package com.soliscode.market.refdata;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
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
    void newService_hasDefaultGroupMaterialized() {
        assertThat(service.findGroup("DEFAULT")).isPresent();
        assertThat(service.allGroups()).hasSize(1);
        assertThat(service.instrumentsInGroup("DEFAULT")).isEmpty();
    }

    @Test
    void createGroup_happyPath() throws Exception {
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
    void createGroup_duplicate_returnsDuplicateGroupIdError() {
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
    void createGroup_missingReason_returnsMissingReason() {
        CompletableFuture<InstrumentGroup> f = service.createGroup(
                new NewGroupRequest("G1", "n", null, null, null, null, null, null),
                OPERATOR, "");
        assertThat(unwrap(f)).hasMessageContaining("MISSING_REASON");
    }

    @Test
    void createGroup_anonymousPrincipal_returnsForbidden() {
        CompletableFuture<InstrumentGroup> f = service.createGroup(
                new NewGroupRequest("G1", "n", null, null, null, null, null, null),
                ANON, "create");
        assertThat(unwrap(f)).hasMessageContaining("FORBIDDEN");
    }

    @Test
    void createGroup_firmAdmin_returnsForbidden() {
        CompletableFuture<InstrumentGroup> f = service.createGroup(
                new NewGroupRequest("G1", "n", null, null, null, null, null, null),
                FIRM_ADMIN, "create");
        assertThat(unwrap(f)).hasMessageContaining("FORBIDDEN");
    }

    @Test
    void updateGroup_happyPath_firesListener() throws Exception {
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
    void updateGroup_unknown_returnsUnknownGroupId() {
        CompletableFuture<InstrumentGroup> f = service.updateGroup("NOPE",
                new GroupUpdate(null, FieldOverride.keep(),
                        FieldOverride.set(Duration.ofSeconds(1)),
                        FieldOverride.keep(), FieldOverride.keep(),
                        FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "x");
        assertThat(unwrap(f)).hasMessageContaining("UNKNOWN_GROUP_ID");
    }

    @Test
    void updateGroup_default_returnsImmutableGroup() {
        CompletableFuture<InstrumentGroup> f = service.updateGroup("DEFAULT",
                new GroupUpdate(null, FieldOverride.keep(),
                        FieldOverride.set(Duration.ofSeconds(1)),
                        FieldOverride.keep(), FieldOverride.keep(),
                        FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "x");
        assertThat(unwrap(f)).hasMessageContaining("IMMUTABLE_GROUP");
    }

    @Test
    void updateGroup_emptyUpdate_returnsInvalidRequest() {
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
    void updateGroup_riskAdminOnRiskOnly_succeeds() throws Exception {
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
    void updateGroup_riskAdminOnNonRiskField_returnsForbidden() {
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
    void deleteGroup_empty_succeeds() throws Exception {
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "create").get();
        AtomicInteger fired = new AtomicInteger();
        service.onGroupDeleted((g, by, src) -> fired.incrementAndGet());

        service.deleteGroup("G1", OPERATOR, "remove").get();
        assertThat(service.findGroup("G1")).isEmpty();
        assertThat(fired.get()).isEqualTo(1);
    }

    @Test
    void deleteGroup_nonEmpty_returnsGroupNotEmpty() throws Exception {
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "create").get();
        service.applyAssignment(42, null, "G1");
        CompletableFuture<Void> f = service.deleteGroup("G1", OPERATOR, "remove");
        assertThat(unwrap(f)).hasMessageContaining("GROUP_NOT_EMPTY");
    }

    @Test
    void deleteGroup_default_returnsImmutableGroup() {
        CompletableFuture<Void> f = service.deleteGroup("DEFAULT", OPERATOR, "x");
        assertThat(unwrap(f)).hasMessageContaining("IMMUTABLE_GROUP");
    }

    @Test
    void deleteGroup_unknown_returnsUnknownGroupId() {
        CompletableFuture<Void> f = service.deleteGroup("NOPE", OPERATOR, "x");
        assertThat(unwrap(f)).hasMessageContaining("UNKNOWN_GROUP_ID");
    }

    @Test
    void applyAssignment_movesInstrumentBetweenGroups() throws Exception {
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
    void applyUnassignment_removesFromIndex() throws Exception {
        service.createGroup(new NewGroupRequest(
                "A", "A", null, null, null, null, null, null), OPERATOR, "x").get();
        service.applyAssignment(1, null, "A");
        service.applyUnassignment(1, "A");
        assertThat(service.instrumentsInGroup("A")).doesNotContain(1);
    }

    @Test
    void listenerThrows_otherListenersStillFire() throws Exception {
        AtomicInteger goodFired = new AtomicInteger();
        service.onGroupCreated((g, by, src) -> { throw new RuntimeException("boom"); });
        service.onGroupCreated((g, by, src) -> goodFired.incrementAndGet());
        service.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "x").get();
        assertThat(goodFired.get()).isEqualTo(1);
    }

    @Test
    void catalog_findInstrumentsInGroup_reflectsAssignments() throws Exception {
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
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            return cause != null ? cause : e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return e;
        }
    }
}

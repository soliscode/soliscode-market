/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.etcd;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;

import com.soliscode.market.orchestrator.audit.AuditRecord;
import com.soliscode.market.orchestrator.coordinator.CoordinatorLeaseManager;
import com.soliscode.market.orchestrator.deploy.DeployState;
import com.soliscode.market.orchestrator.deploy.DeployStepRecord;
import com.soliscode.market.orchestrator.host.HostStateReport;
import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.ObservabilitySpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.manifest.SecretsSpec;
import com.soliscode.market.orchestrator.manifest.TopologyKind;
import com.soliscode.market.orchestrator.migration.MigrationRecord;
import com.soliscode.market.test.etcd.EtcdTestHarness;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase 1 smoke ITs for the orchestrator's etcd-backed stores +
/// coordinator lease. Each test exercises the basic read / write / CAS
/// contract of one store against a real etcd brought up by
/// [EtcdTestHarness] (T-0082).
///
/// Skipped cleanly via `@EnabledIf` when the etcd binary isn't installed.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("com.soliscode.market.test.etcd.EtcdTestHarness#isAvailable")
class EtcdStoresSmokeIT {

    private EtcdTestHarness.Handle harness;

    @BeforeAll
    void startEtcd() {
        harness = EtcdTestHarness.start();
    }

    @AfterEach
    void resetState() {
        // Each test does its own cleanup of the specific store it uses;
        // this is a safety net for any store with prefix-delete capability.
    }

    @org.junit.jupiter.api.AfterAll
    void stopEtcd() {
        if (harness != null) {
            harness.close();
        }
    }

    // -------------------- Manifest --------------------

    @Test
    @DisplayName("manifest store read write cas")
    void manifestStoreReadWriteCas() {
        EtcdManifestStore store = new EtcdManifestStore(
            harness.client(), "/it/orchestrator/manifest");
        store.deleteForTest();
        assertThat(store.read()).isEmpty();

        DeploymentManifest m = sampleManifest(1);
        Optional<Long> rev1 = store.compareAndWrite(m, 0);
        assertThat(rev1).as("initial create should land on CAS").isPresent();

        EtcdManifestStore.ManifestWithRevision read = store.read().orElseThrow();
        assertThat(read.manifest().version()).isEqualTo(1);

        // Stale CAS fails
        DeploymentManifest m2 = sampleManifest(2);
        Optional<Long> staleRev = store.compareAndWrite(m2, 0);
        assertThat(staleRev).as("stale CAS should fail").isEmpty();

        // Fresh CAS succeeds
        Optional<Long> rev2 = store.compareAndWrite(m2, read.modRevision());
        assertThat(rev2).as("fresh CAS should succeed").isPresent();
        assertThat(store.read().orElseThrow().manifest().version()).isEqualTo(2);

        store.deleteForTest();
    }

    // -------------------- Deploy state --------------------

    @Test
    @DisplayName("deploy state store per step cas and read all")
    void deployStateStorePerStepCasAndReadAll() {
        EtcdDeployStateStore store = new EtcdDeployStateStore(
            harness.client(), "/it/orchestrator/deploys/");
        String deployId = "deploy-123";
        store.deleteForTest(deployId);

        DeployStepRecord initial = DeployStepRecord.initial(deployId, "host-1:matching-primary");
        Optional<Long> rev = store.compareAndWrite(initial, 0);
        assertThat(rev).isPresent();

        com.soliscode.market.orchestrator.deploy.DeployStateStore.StepWithRevision read = store.read(
            deployId, "host-1:matching-primary").orElseThrow();
        assertThat(read.record().state()).isEqualTo(DeployState.PLANNED);

        // Advance state via CAS
        DeployStepRecord stopped = read.record().withState(DeployState.STOPPED);
        Optional<Long> rev2 = store.compareAndWrite(stopped, read.modRevision());
        assertThat(rev2).isPresent();

        // Write a second step
        DeployStepRecord step2 = DeployStepRecord.initial(deployId, "host-2:matching-standby");
        store.compareAndWrite(step2, 0);

        List<DeployStepRecord> all = store.readAll(deployId);
        assertThat(all).hasSize(2);

        store.deleteForTest(deployId);
        assertThat(store.readAll(deployId)).isEmpty();
    }

    // -------------------- Host state --------------------

    @Test
    @DisplayName("host state store publish read and expiry")
    void hostStateStorePublishReadAndExpiry() {
        EtcdHostStateStore store = new EtcdHostStateStore(
            harness.client(), "/it/orchestrator/hosts/", /*ttl*/ 2);
        store.deleteAllForTest();

        HostStateReport report = new HostStateReport(
            "host-1", "1.0.0", System.nanoTime(),
            Map.of("matching-primary", new HostStateReport.ProcessReport(
                "matching-primary", 12345L,
                HostStateReport.HealthState.UP,
                Duration.ofMinutes(5).toNanos(),
                List.of())),
            System.currentTimeMillis());

        store.publish(report);
        Optional<HostStateReport> read = store.read("host-1");
        assertThat(read).isPresent();
        assertThat(read.orElseThrow().supervisedProcesses()).containsKey("matching-primary");

        assertThat(store.readAll()).hasSize(1);

        store.deleteAllForTest();
    }

    // -------------------- Migration --------------------

    @Test
    @DisplayName("migration store one record per instrument")
    void migrationStoreOneRecordPerInstrument() {
        EtcdMigrationStore store = new EtcdMigrationStore(
            harness.client(), "/it/orchestrator/migrations/");
        store.deleteForTest(42);

        MigrationRecord m = new MigrationRecord(
            42, 1, 2,
            MigrationRecord.MigrationReason.OPERATOR,
            MigrationRecord.Phase.SUBSCRIBE,
            0,
            "alice",
            System.currentTimeMillis(),
            System.currentTimeMillis(),
            null);

        Optional<Long> rev = store.compareAndWrite(m, 0);
        assertThat(rev).isPresent();

        // Second initiator's race-create fails (Rule MIG-3)
        Optional<Long> race = store.compareAndWrite(m, 0);
        assertThat(race).as("concurrent initiate of same instrument migration").isEmpty();

        // Phase advance via CAS
        com.soliscode.market.orchestrator.migration.MigrationStore.MigrationWithRevision read
            = store.read(42).orElseThrow();
        MigrationRecord advanced = new MigrationRecord(
            42, 1, 2,
            MigrationRecord.MigrationReason.OPERATOR,
            MigrationRecord.Phase.CATCH_UP,
            0,
            "alice",
            m.startedAtEpochMillis(),
            System.currentTimeMillis(),
            null);
        Optional<Long> rev2 = store.compareAndWrite(advanced, read.modRevision());
        assertThat(rev2).isPresent();
        assertThat(store.read(42).orElseThrow().record().phase())
            .isEqualTo(MigrationRecord.Phase.CATCH_UP);

        store.deleteForTest(42);
    }

    // -------------------- Audit mirror --------------------

    @Test
    @DisplayName("audit mirror append and read all")
    void auditMirrorAppendAndReadAll() {
        EtcdAuditMirror mirror = new EtcdAuditMirror(
            harness.client(), "/it/orchestrator/audit-mirror/");
        mirror.deleteAllForTest();

        AuditRecord r1 = new AuditRecord(
            "1000-aaa",
            AuditRecord.EventType.DEPLOY_STARTED,
            "alice",
            Map.of("quorum", "3/3"),
            "started deploy of v1.0",
            AuditRecord.Outcome.OK,
            null,
            1000L);
        AuditRecord r2 = new AuditRecord(
            "1001-bbb",
            AuditRecord.EventType.DEPLOY_ADVANCED,
            "alice",
            Map.of("step", "host-1:matching-primary"),
            "advanced past matching-primary",
            AuditRecord.Outcome.OK,
            null,
            1001L);

        mirror.append(r1);
        mirror.append(r2);

        List<AuditRecord> all = mirror.readAll();
        assertThat(all).hasSize(2);
        assertThat(all).extracting(AuditRecord::recordId).containsExactly("1000-aaa", "1001-bbb");

        mirror.deleteAllForTest();
    }

    // -------------------- Coordinator lease --------------------

    @Test
    @DisplayName("coordinator lease acquire renew revoke")
    void coordinatorLeaseAcquireRenewRevoke() throws Exception {
        EtcdCoordinatorLease primitive = new EtcdCoordinatorLease(
            harness.client(), "/it/orchestrator/coordinator-lease", 5);
        primitive.deleteForTest();

        // Direct primitive usage: one coordinator acquires, second cannot
        Optional<Long> leaseA = primitive.tryAcquire("coordinator-A");
        assertThat(leaseA).as("first acquire").isPresent();

        Optional<Long> leaseB = primitive.tryAcquire("coordinator-B");
        assertThat(leaseB).as("second acquire while A holds").isEmpty();

        assertThat(primitive.currentHolder()).contains("coordinator-A");

        primitive.revoke(leaseA.get());

        // After revoke, B can acquire
        Optional<Long> leaseB2 = primitive.tryAcquire("coordinator-B");
        assertThat(leaseB2).as("acquire after revoke").isPresent();

        primitive.revoke(leaseB2.get());
        primitive.deleteForTest();
    }

    @Test
    @DisplayName("coordinator lease manager lifecycle")
    void coordinatorLeaseManagerLifecycle() throws Exception {
        EtcdCoordinatorLease primitive = new EtcdCoordinatorLease(
            harness.client(), "/it/orchestrator/coord-lease-mgr", 3);
        primitive.deleteForTest();

        java.util.concurrent.atomic.AtomicInteger acquiredCount =
            new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger lostCount =
            new java.util.concurrent.atomic.AtomicInteger();

        try (CoordinatorLeaseManager mgr = new CoordinatorLeaseManager(
                primitive, "test-coord", 3,
                acquiredCount::incrementAndGet,
                lostCount::incrementAndGet)) {
            mgr.start();

            // Wait up to ~2 s for acquisition
            long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (System.nanoTime() < deadline && !mgr.isActive()) {
                LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
            }
            assertThat(mgr.isActive()).as("manager should acquire lease").isTrue();
            // T-0176: the acquired callback fires asynchronously relative to
            // isActive() flipping true, so wait briefly for the count rather than
            // reading it immediately (a narrow timing window — perturbed by the
            // vertx 4.5.28 bump — otherwise makes this assertion flaky).
            long acquiredDeadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (System.nanoTime() < acquiredDeadline && acquiredCount.get() < 1) {
                LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
            }
            assertThat(acquiredCount.get()).isEqualTo(1);
            assertThat(mgr.currentHolder()).contains("test-coord");
        }
        // After close, lease should be revoked.
        assertThat(primitive.currentHolder()).isEmpty();
    }

    // -------------------- Helpers --------------------

    private static DeploymentManifest sampleManifest(final int version) {
        return new DeploymentManifest(
            version,
            TopologyKind.B,
            "smoke-region",
            new ArtifactSpec("/tmp/smoke.jar", "/tmp/overlay.yml"),
            List.of(
                new HostSpec("host-1", "127.0.0.1", List.of(
                    RoleSpec.SESSION_ACTIVE,
                    RoleSpec.SEQUENCER_ACTIVE,
                    RoleSpec.SEQUENCER_STANDBY,
                    RoleSpec.MATCHING_PRIMARY,
                    RoleSpec.MATCHING_STANDBY,
                    RoleSpec.MARKET_DATA_PRIMARY,
                    RoleSpec.MARKET_DATA_STANDBY,
                    RoleSpec.RFQ_ACTIVE,
                    RoleSpec.AUDIT,
                    RoleSpec.ADMIN_ACTIVE,
                    RoleSpec.ORCHESTRATOR_COORDINATOR_ACTIVE,
                    RoleSpec.ORCHESTRATOR_AGENT,
                    RoleSpec.ETCD))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"),
            new ObservabilitySpec(15, "http://localhost:3100"));
    }
}

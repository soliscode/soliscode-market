/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.soliscode.market.orchestrator.deploy.DeployDriver;
import com.soliscode.market.orchestrator.deploy.DeployHandle;
import com.soliscode.market.orchestrator.deploy.DeployStatus;
import com.soliscode.market.orchestrator.etcd.EtcdManifestStore;
import com.soliscode.market.orchestrator.failover.FailoverPolicy;
import com.soliscode.market.orchestrator.failover.ShardFailoverHandler;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.ManifestValidator;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.marketdata.MarketDataLayer;
import com.soliscode.market.orchestrator.marketdata.MarketDataSlotBinder;
import com.soliscode.market.orchestrator.marketdata.MarketDataSlotBinding;
import com.soliscode.market.orchestrator.migration.InstrumentMigrator;
import com.soliscode.market.orchestrator.migration.MigrationHandle;
import com.soliscode.market.orchestrator.migration.MigrationRecord;
import com.soliscode.market.orchestrator.migration.MigrationStatus;
import com.soliscode.market.orchestrator.session.SessionBinding;
import com.soliscode.market.orchestrator.session.SessionFailoverPolicy;

/// Coordinator-side REST surface consumed by `OrchestratorCli` (and any
/// other tooling that wants programmatic access).
///
/// Endpoints (mirroring F-036 design.md §1.3):
///
/// | Path | Verb | Purpose |
/// |---|---|---|
/// | `/coordinator/v1/status` | GET | Coordinator status summary |
/// | `/coordinator/v1/manifests/apply` | POST | Submit a new manifest; starts a rolling deploy |
/// | `/coordinator/v1/deploys/{deployId}/status` | GET | Per-deploy status snapshot |
/// | `/coordinator/v1/deploys/{deployId}/advance` | POST | Manually advance a deploy step |
/// | `/coordinator/v1/deploys/{deployId}/abort` | POST | Abort an in-flight deploy |
/// | `/coordinator/v1/failover/{shardId}` | POST | Trigger a failover for one shard |
/// | `/coordinator/v1/migrations` | POST | Start an instrument migration |
/// | `/coordinator/v1/migrations/{instrumentId}` | GET | Migration status |
/// | `/coordinator/v1/migrations/{instrumentId}/cancel` | POST | Cancel a migration |
///
/// **Auth**: v1 uses a shared bearer token validated by a Spring
/// `HandlerInterceptor` configured in `OrchestratorCoordinatorApplication`;
/// production hardens to mTLS in Phase 8.
///
/// Surface design notes:
///
///   - All write endpoints return a structured JSON body with at least
///     a stable id (`deployId` / `instrumentId`) so the CLI can poll
///     status.
///   - All read endpoints return either 200 + body or 404 + error
///     message; no other status codes for normal operation.
///   - 5xx results indicate an orchestrator-internal error (etcd
///     unavailable, manifest violates schema, etc).
@RestController
@RequestMapping("/coordinator/v1")
public final class CoordinatorRestApi {

    private final DeployDriver deployDriver;
    private final ShardFailoverHandler failoverHandler;
    private final FailoverPolicy failoverPolicy;
    private final InstrumentMigrator migrator;
    private final ManifestValidator manifestValidator;
    private final SessionFailoverPolicy sessionPolicy;
    private final HostDrainer hostDrainer;
    private final EtcdManifestStore manifestStore;
    private final MarketDataSlotBinder marketDataSlots;
    private final MarketDataLayer marketDataLayer;

    /// Creates the coordinator REST surface over its collaborating services.
    ///
    /// @param deployDriverArg drives rolling deploys
    /// @param failoverHandlerArg handles per-shard failover
    /// @param failoverPolicyArg supplies failover counters for the status summary
    /// @param migratorArg drives instrument migrations
    /// @param manifestValidatorArg validates submitted manifests
    /// @param sessionPolicyArg governs session-binding requests
    /// @param hostDrainerArg drains all roles from a host
    /// @param manifestStoreArg where an applied manifest is recorded (T-0092)
    /// @param marketDataSlotsArg binds the market-data layer's slots (T-0266)
    /// @param marketDataLayerArg what changes when a manifest resizes the layer (T-0266)
    public CoordinatorRestApi(final DeployDriver deployDriverArg,
                                final ShardFailoverHandler failoverHandlerArg,
                                final FailoverPolicy failoverPolicyArg,
                                final InstrumentMigrator migratorArg,
                                final ManifestValidator manifestValidatorArg,
                                final SessionFailoverPolicy sessionPolicyArg,
                                final HostDrainer hostDrainerArg,
                                final EtcdManifestStore manifestStoreArg,
                                final MarketDataSlotBinder marketDataSlotsArg,
                                final MarketDataLayer marketDataLayerArg) {
        this.deployDriver = deployDriverArg;
        this.failoverHandler = failoverHandlerArg;
        this.failoverPolicy = failoverPolicyArg;
        this.migrator = migratorArg;
        this.manifestValidator = manifestValidatorArg;
        this.sessionPolicy = sessionPolicyArg;
        this.hostDrainer = hostDrainerArg;
        this.manifestStore = manifestStoreArg;
        this.marketDataSlots = marketDataSlotsArg;
        this.marketDataLayer = marketDataLayerArg;
    }

    /// Returns a coordinator status summary.
    ///
    /// @return failover invocation, success, and failure counters
    @GetMapping("/status")
    public Map<String, Object> status() {
        return Map.of(
            "failoverInvocations", failoverPolicy.failoverInvocations(),
            "failoverSuccesses", failoverPolicy.failoverSuccesses(),
            "failoverFailures", failoverPolicy.failoverFailures());
    }

    /// Validates and applies a new manifest, starting a rolling deploy.
    ///
    /// T-0092: the manifest is recorded in etcd first. The deploy's launch commands and agent
    /// addresses are resolved from the recorded manifest (`ManifestHostResolver`,
    /// `HttpAgentClient`); before, nothing recorded it, and every step of a deploy failed with
    /// "No manifest in etcd".
    ///
    /// @param body the apply request carrying the manifest and operator
    /// @return 200 with the new `deployId`, 400 if the manifest is invalid, 409 if another manifest
    ///     was recorded concurrently
    @PostMapping("/manifests/apply")
    public ResponseEntity<Map<String, Object>> applyManifest(
            final @RequestBody ApplyManifestRequest body) {
        ManifestValidator.ValidationResult validation = manifestValidator.validate(body.manifest());
        if (!validation.valid()) {
            return ResponseEntity.badRequest().body(Map.of(
                "error", "manifest_invalid",
                "errors", validation.errors()));
        }
        // T-0266: a scale-down of the market-data layer must not leave a participant without its slot.
        DeploymentManifest previous = manifestStore.read().map(EtcdManifestStore.ManifestWithRevision::manifest)
            .orElse(null);
        List<String> refusals = new java.util.ArrayList<>(marketDataLayer.refusals(previous, body.manifest()));
        refusals.addAll(deployDriver.problems(body.manifest())); // T-0522: the ports it would give
        if (!refusals.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(
                "error", "manifest_invalid",
                "errors", refusals));
        }
        if (!record(body.manifest())) {
            return ResponseEntity.status(409).body(Map.of(
                "error", "manifest_changed",
                "errors", List.of("another manifest was recorded concurrently; apply again")));
        }
        java.util.Set<RoleSpec> only = new java.util.HashSet<>();
        for (final String role : body.roles() == null ? List.<String>of() : body.roles()) {
            only.add(RoleSpec.fromWire(role));
        }
        if (previous != null && only.equals(java.util.Set.of(RoleSpec.MARKET_DATA))) {
            // T-0266: resizing the market-data layer starts its new processes and stops its dropped
            // ones; every other process keeps running.
            int stopped = marketDataLayer.stopRemoved(previous, body.manifest());
            java.util.Set<String> added = marketDataLayer.added(previous, body.manifest());
            if (added.isEmpty()) {
                return ResponseEntity.ok(Map.of("deployId", "", "stopped", stopped));
            }
            DeployHandle handle = deployDriver.startDeploy(body.manifest(), body.operator(), only, added::contains);
            return ResponseEntity.ok(Map.of("deployId", handle.deployId(), "stopped", stopped));
        }
        sessionPolicy.replaceStaleBindings(body.manifest());
        DeployHandle handle = deployDriver.startDeploy(body.manifest(), body.operator(), only);
        return ResponseEntity.ok(Map.of(
            "deployId", handle.deployId()));
    }

    /// Returns the status snapshot for a deploy.
    ///
    /// @param deployId the deploy to query
    /// @return the deploy's current status snapshot
    @GetMapping("/deploys/{deployId}/status")
    public DeployStatus deployStatus(final @PathVariable String deployId) {
        return deployDriver.status(deployId);
    }

    /// Manually advances a deploy to its next step.
    ///
    /// @param deployId the deploy to advance
    /// @return the deploy's status snapshot after advancing
    @PostMapping("/deploys/{deployId}/advance")
    public DeployStatus deployAdvance(final @PathVariable String deployId) {
        return deployDriver.advance(deployId);
    }

    /// Aborts an in-flight deploy.
    ///
    /// @param deployId the deploy to abort
    /// @return 200 with the deploy id and an `aborted` confirmation flag
    @PostMapping("/deploys/{deployId}/abort")
    public ResponseEntity<Map<String, Object>> deployAbort(final @PathVariable String deployId) {
        deployDriver.abort(deployId);
        return ResponseEntity.ok(Map.of("deployId", deployId, "aborted", true));
    }

    /// Triggers a failover for one shard.
    ///
    /// @param shardId the shard to fail over
    /// @return 200 with the shard id and new primary, or 500 on failure
    @PostMapping("/failover/{shardId}")
    public ResponseEntity<Map<String, Object>> failover(final @PathVariable int shardId) {
        try {
            String newPrimary = failoverHandler.handle(shardId);
            return ResponseEntity.ok(Map.of(
                "shardId", shardId,
                "newPrimary", newPrimary));
        } catch (final RuntimeException e) {
            return ResponseEntity.internalServerError().body(Map.of(
                "error", "failover_failed",
                "message", Optional.ofNullable(e.getMessage()).orElse("(no detail)")));
        }
    }

    /// Starts an instrument migration between shards.
    ///
    /// @param body the migration request (instrument, source/target shard, reason, operator)
    /// @return 200 with the `instrumentId`, or 409 if a migration conflicts
    @PostMapping("/migrations")
    public ResponseEntity<Map<String, Object>> startMigration(final @RequestBody MigrationRequest body) {
        // T-0522 (ADR 057, section 5): each gateway's route is moved by its own migration follower, so
        // with several gateways a live move is refused until T-0525 removes it.
        int gateways = manifestStore.read().map(recorded -> recorded.manifest().gateways()).orElse(1);
        if (gateways > 1) {
            return ResponseEntity.status(409).body(Map.of(
                "error", "migration_refused",
                "message", "a live move cannot run with " + gateways + " gateways (T-0525)"));
        }
        try {
            MigrationHandle handle = migrator.migrate(
                body.instrumentId(),
                body.sourceShardId(),
                body.targetShardId(),
                MigrationRecord.MigrationReason.valueOf(body.reason()),
                body.operator());
            return ResponseEntity.ok(Map.of(
                "instrumentId", handle.instrumentId()));
        } catch (final IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of(
                "error", "migration_conflict",
                "message", Optional.ofNullable(e.getMessage()).orElse("(no detail)")));
        }
    }

    /// Returns the status of an instrument migration.
    ///
    /// @param instrumentId the instrument whose migration to query
    /// @return the migration's current status
    @GetMapping("/migrations/{instrumentId}")
    public MigrationStatus migrationStatus(final @PathVariable int instrumentId) {
        return migrator.status(instrumentId);
    }

    /// Cancels an in-flight instrument migration.
    ///
    /// @param instrumentId the instrument whose migration to cancel
    /// @return 200 with the instrument id and a `cancelled` confirmation flag
    @PostMapping("/migrations/{instrumentId}/cancel")
    public ResponseEntity<Map<String, Object>> cancelMigration(final @PathVariable int instrumentId) {
        migrator.cancel(instrumentId);
        return ResponseEntity.ok(Map.of(
            "instrumentId", instrumentId,
            "cancelled", true));
    }

    /// Binds the active session host for a region.
    ///
    /// @param body the bind request (region, active host, operator)
    /// @return 200 with the bound region/host/timestamp, or 409 on conflict
    @PostMapping("/session/bind")
    public ResponseEntity<Map<String, Object>> bindSession(final @RequestBody SessionBindRequest body) {
        try {
            SessionBinding bound = sessionPolicy.requestBind(
                body.region(), body.gatewayOrDefault(), body.activeHostId(), body.operator());
            return ResponseEntity.ok(Map.of(
                "region", bound.region(),
                "gateway", body.gatewayOrDefault(),
                "activeHostId", bound.activeHostId(),
                "boundAtEpochMillis", bound.boundAtEpochMillis()));
        } catch (final IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of(
                "error", "session_bind_conflict",
                "message", Optional.ofNullable(e.getMessage()).orElse("(no detail)")));
        }
    }

    /// T-0266: binds a slot of the market-data layer to a process by hand (the coordinator does
    /// it itself when a holder is lost).
    ///
    /// @param body the slot, the process and the operator
    /// @return 200 with the binding, 400 for an unknown slot or process, 409 on a concurrent write
    @PostMapping("/market-data/bind")
    public ResponseEntity<Map<String, Object>> bindMarketDataSlot(final @RequestBody MarketDataBindRequest body) {
        try {
            MarketDataSlotBinding bound = marketDataSlots.bind(body.slot(), body.process(), body.operator());
            return ResponseEntity.ok(Map.of(
                "slot", bound.slot(),
                "process", bound.process(),
                "boundAtEpochMillis", bound.boundAtEpochMillis()));
        } catch (final IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                "error", "market_data_bind_invalid",
                "message", Optional.ofNullable(e.getMessage()).orElse("(no detail)")));
        } catch (final IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of(
                "error", "market_data_bind_conflict",
                "message", Optional.ofNullable(e.getMessage()).orElse("(no detail)")));
        }
    }

    /// T-0266: the market-data layer's slots and their holders.
    ///
    /// @return the slots, in order
    @GetMapping("/market-data/slots")
    public List<MarketDataSlotBinder.SlotStatus> marketDataSlots() {
        return marketDataSlots.slots();
    }

    /// Returns the current session binding for a region.
    ///
    /// @param region the region to query
    /// @param gateway T-0522: the gateway, default 1
    /// @return 200 with the current binding, or 404 if none exists
    @GetMapping("/session/{region}/binding")
    public ResponseEntity<Object> sessionBinding(final @PathVariable String region,
            final @RequestParam(name = "gateway", defaultValue = "1") int gateway) {
        return sessionPolicy.currentBinding(region, gateway)
            .<ResponseEntity<Object>>map(b -> ResponseEntity.ok((Object) b))
            .orElse(ResponseEntity.status(404).body(Map.of(
                "error", "session_binding_not_found",
                "region", region)));
    }

    /// Drains all roles from a host.
    ///
    /// @param hostId the host to drain
    /// @param body the drain request carrying the operator identity
    /// @return 200 if fully drained, or 207 (Multi-Status) on partial failure,
    ///     with the host id, stopped roles, and failures
    @PostMapping("/hosts/{hostId}/drain")
    public ResponseEntity<Map<String, Object>> drainHost(
            final @PathVariable String hostId,
            final @RequestBody DrainRequest body) {
        HostDrainer.DrainResult result = hostDrainer.drain(hostId, body.operator());
        int status = result.fullySuccessful() ? 200 : 207; // 207 = Multi-Status (partial)
        return ResponseEntity.status(status).body(Map.of(
            "hostId", result.hostId(),
            "stoppedRoles", result.stoppedRoles(),
            "failures", result.failures()));
    }

    // ---- request bodies ----

    /// Request body for `POST /manifests/apply`.
    ///
    /// @param manifest the manifest to apply (required)
    /// @param operator the operator submitting the manifest (required)
    /// @param roles T-0092: the roles to roll (wire names, e.g. `matching-primary`); empty or absent
    ///     for every supervised role
    public record ApplyManifestRequest(DeploymentManifest manifest, String operator,
                                       @org.jspecify.annotations.Nullable List<String> roles) {
        /// Validates that the manifest and operator are present.
        public ApplyManifestRequest {
            if (manifest == null) {
                throw new IllegalArgumentException("manifest required");
            }
            if (operator == null || operator.isBlank()) {
                throw new IllegalArgumentException("operator required");
            }
            roles = roles == null ? List.of() : List.copyOf(roles);
        }
    }

    /// Request body for `POST /migrations`.
    ///
    /// @param instrumentId the instrument to migrate (must be positive)
    /// @param sourceShardId the shard the instrument is migrating from
    /// @param targetShardId the shard the instrument is migrating to
    /// @param reason the migration reason name (a `MigrationReason` value, required)
    /// @param operator the operator initiating the migration (required)
    public record MigrationRequest(
        int instrumentId,
        int sourceShardId,
        int targetShardId,
        String reason,
        String operator
    ) {
        /// Validates the instrument id, reason, and operator.
        public MigrationRequest {
            if (instrumentId <= 0) {
                throw new IllegalArgumentException("instrumentId must be positive");
            }
            if (reason == null) {
                throw new IllegalArgumentException("reason required");
            }
            if (operator == null || operator.isBlank()) {
                throw new IllegalArgumentException("operator required");
            }
        }
    }

    /// Request body for `POST /market-data/bind` (T-0266).
    ///
    /// @param slot the slot
    /// @param process the process to hold it
    /// @param operator the operator performing the bind (required)
    public record MarketDataBindRequest(int slot, int process, String operator) {
        /// Validates that the operator is present.
        public MarketDataBindRequest {
            if (operator == null || operator.isBlank()) {
                throw new IllegalArgumentException("operator required");
            }
        }
    }

    /// Request body for `POST /session/bind`.
    ///
    /// @param region the region to bind (required)
    /// @param activeHostId the host to make active for the region (required)
    /// @param operator the operator performing the bind (required)
    /// @param gateway T-0522: the gateway whose binding is written; null = 1
    public record SessionBindRequest(String region, String activeHostId, String operator,
            @Nullable Integer gateway) {

        /// Validates that region, active host, and operator are present.
        public SessionBindRequest {
            if (region == null || region.isBlank()) {
                throw new IllegalArgumentException("region required");
            }
            if (activeHostId == null || activeHostId.isBlank()) {
                throw new IllegalArgumentException("activeHostId required");
            }
            if (operator == null || operator.isBlank()) {
                throw new IllegalArgumentException("operator required");
            }
        }

        /// A request as before T-0522: gateway 1's binding.
        ///
        /// @param regionArg the region to bind
        /// @param activeHostIdArg the host to make active
        /// @param operatorArg the operator performing the bind
        public SessionBindRequest(final String regionArg, final String activeHostIdArg, final String operatorArg) {
            this(regionArg, activeHostIdArg, operatorArg, null);
        }

        /// The gateway, 1 when not given.
        ///
        /// @return the gateway
        public int gatewayOrDefault() {
            return gateway != null && gateway > 0 ? gateway : 1;
        }
    }

    /// Request body for `POST /hosts/{hostId}/drain`.
    ///
    /// @param operator the operator performing the drain (required)
    public record DrainRequest(String operator) {
        /// Validates that the operator is present.
        public DrainRequest {
            if (operator == null || operator.isBlank()) {
                throw new IllegalArgumentException("operator required");
            }
        }
    }


    /// Records the manifest over the one etcd holds, if no other is recorded in between.
    private boolean record(final DeploymentManifest manifest) {
        long revision = manifestStore.read().map(EtcdManifestStore.ManifestWithRevision::modRevision).orElse(0L);
        return manifestStore.compareAndWrite(manifest, revision).isPresent();
    }
}

package com.soliscode.market.orchestrator.coordinator;

import java.util.Map;
import java.util.Optional;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soliscode.market.orchestrator.deploy.DeployDriver;
import com.soliscode.market.orchestrator.deploy.DeployHandle;
import com.soliscode.market.orchestrator.deploy.DeployStatus;
import com.soliscode.market.orchestrator.failover.FailoverPolicy;
import com.soliscode.market.orchestrator.failover.ShardFailoverHandler;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.ManifestValidator;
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

    public CoordinatorRestApi(final DeployDriver deployDriverArg,
                                final ShardFailoverHandler failoverHandlerArg,
                                final FailoverPolicy failoverPolicyArg,
                                final InstrumentMigrator migratorArg,
                                final ManifestValidator manifestValidatorArg,
                                final SessionFailoverPolicy sessionPolicyArg,
                                final HostDrainer hostDrainerArg) {
        this.deployDriver = deployDriverArg;
        this.failoverHandler = failoverHandlerArg;
        this.failoverPolicy = failoverPolicyArg;
        this.migrator = migratorArg;
        this.manifestValidator = manifestValidatorArg;
        this.sessionPolicy = sessionPolicyArg;
        this.hostDrainer = hostDrainerArg;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return Map.of(
            "failoverInvocations", failoverPolicy.failoverInvocations(),
            "failoverSuccesses", failoverPolicy.failoverSuccesses(),
            "failoverFailures", failoverPolicy.failoverFailures());
    }

    @PostMapping("/manifests/apply")
    public ResponseEntity<Map<String, Object>> applyManifest(
            final @RequestBody ApplyManifestRequest body) {
        ManifestValidator.ValidationResult validation = manifestValidator.validate(body.manifest());
        if (!validation.valid()) {
            return ResponseEntity.badRequest().body(Map.of(
                "error", "manifest_invalid",
                "errors", validation.errors()));
        }
        DeployHandle handle = deployDriver.startDeploy(body.manifest(), body.operator());
        return ResponseEntity.ok(Map.of(
            "deployId", handle.deployId()));
    }

    @GetMapping("/deploys/{deployId}/status")
    public DeployStatus deployStatus(final @PathVariable String deployId) {
        return deployDriver.status(deployId);
    }

    @PostMapping("/deploys/{deployId}/advance")
    public DeployStatus deployAdvance(final @PathVariable String deployId) {
        return deployDriver.advance(deployId);
    }

    @PostMapping("/deploys/{deployId}/abort")
    public ResponseEntity<Map<String, Object>> deployAbort(final @PathVariable String deployId) {
        deployDriver.abort(deployId);
        return ResponseEntity.ok(Map.of("deployId", deployId, "aborted", true));
    }

    @PostMapping("/failover/{shardId}")
    public ResponseEntity<Map<String, Object>> failover(final @PathVariable int shardId) {
        try {
            String newPrimary = failoverHandler.handle(shardId);
            return ResponseEntity.ok(Map.of(
                "shardId", shardId,
                "newPrimary", newPrimary));
        } catch (RuntimeException e) {
            return ResponseEntity.internalServerError().body(Map.of(
                "error", "failover_failed",
                "message", Optional.ofNullable(e.getMessage()).orElse("(no detail)")));
        }
    }

    @PostMapping("/migrations")
    public ResponseEntity<Map<String, Object>> startMigration(final @RequestBody MigrationRequest body) {
        try {
            MigrationHandle handle = migrator.migrate(
                body.instrumentId(),
                body.sourceShardId(),
                body.targetShardId(),
                MigrationRecord.MigrationReason.valueOf(body.reason()),
                body.operator());
            return ResponseEntity.ok(Map.of(
                "instrumentId", handle.instrumentId()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of(
                "error", "migration_conflict",
                "message", Optional.ofNullable(e.getMessage()).orElse("(no detail)")));
        }
    }

    @GetMapping("/migrations/{instrumentId}")
    public MigrationStatus migrationStatus(final @PathVariable int instrumentId) {
        return migrator.status(instrumentId);
    }

    @PostMapping("/migrations/{instrumentId}/cancel")
    public ResponseEntity<Map<String, Object>> cancelMigration(final @PathVariable int instrumentId) {
        migrator.cancel(instrumentId);
        return ResponseEntity.ok(Map.of(
            "instrumentId", instrumentId,
            "cancelled", true));
    }

    @PostMapping("/session/bind")
    public ResponseEntity<Map<String, Object>> bindSession(final @RequestBody SessionBindRequest body) {
        try {
            SessionBinding bound = sessionPolicy.requestBind(
                body.region(), body.activeHostId(), body.operator());
            return ResponseEntity.ok(Map.of(
                "region", bound.region(),
                "activeHostId", bound.activeHostId(),
                "boundAtEpochMillis", bound.boundAtEpochMillis()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of(
                "error", "session_bind_conflict",
                "message", Optional.ofNullable(e.getMessage()).orElse("(no detail)")));
        }
    }

    @GetMapping("/session/{region}/binding")
    public ResponseEntity<Object> sessionBinding(final @PathVariable String region) {
        return sessionPolicy.currentBinding(region)
            .<ResponseEntity<Object>>map(b -> ResponseEntity.ok((Object) b))
            .orElse(ResponseEntity.status(404).body(Map.of(
                "error", "session_binding_not_found",
                "region", region)));
    }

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

    public record ApplyManifestRequest(DeploymentManifest manifest, String operator) {
        public ApplyManifestRequest {
            if (manifest == null) {
                throw new IllegalArgumentException("manifest required");
            }
            if (operator == null || operator.isBlank()) {
                throw new IllegalArgumentException("operator required");
            }
        }
    }

    public record MigrationRequest(
        int instrumentId,
        int sourceShardId,
        int targetShardId,
        String reason,
        String operator
    ) {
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

    public record SessionBindRequest(String region, String activeHostId, String operator) {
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
    }

    public record DrainRequest(String operator) {
        public DrainRequest {
            if (operator == null || operator.isBlank()) {
                throw new IllegalArgumentException("operator required");
            }
        }
    }

}

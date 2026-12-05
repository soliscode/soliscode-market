/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.session;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.session.SessionBindingStore.BindingWithRevision;

/// Orchestrator-side policy that owns the per-region session binding.
///
/// Two triggers for changing the binding (i.e. promoting a cold-spare
/// session to active):
///
///   1. **Operator command** — via REST / CLI; the operator names the
///      target host explicitly. Used during planned drains or when the
///      operator wants to switch back after host-1 is restored.
///   2. **Automated failover** (Phase 8 hardening) — invoked by the
///      coordinator when `EtcdHostStateStore` reports the current
///      active host as offline (key TTL'd out per Rule AGT-5). Not
///      implemented in Phase 7 (v1 is operator-driven).
///
/// The `SessionColdSpareController` on the named host watches its
/// region's binding key via an etcd watch (analogous to
/// [com.soliscode.market.orchestrator.failover.LeaseObserver] for
/// matching) and binds its QFJ acceptor when it sees its own host id.
/// ADR-024 implication: existing TCP connections terminate; clients
/// reconnect with `ResetOnLogon=Y`.
///
/// Thread safety: `requestBind` is safe to call concurrently — CAS on
/// modRevision serialises competing writes (e.g. operator-CLI and the
/// future automated path racing). Read methods are lock-free.
public final class SessionFailoverPolicy {

    private static final Logger LOG = LoggerFactory.getLogger(SessionFailoverPolicy.class);

    private final SessionBindingStore store;
    private final AuditMirror audit;
    private final java.util.function.Function<String, Optional<String>> coldSpareLookup;

    /// Creates a policy with no cold-spare lookup (no automatic rebind).
    ///
    /// @param storeArg the CAS-able session-binding store
    /// @param auditArg the audit mirror that records bind events
    public SessionFailoverPolicy(final SessionBindingStore storeArg, final AuditMirror auditArg) {
        this(storeArg, auditArg, region -> Optional.empty());
    }

    /// Constructor with a cold-spare lookup callback. The callback
    /// returns the configured cold-spare host id for a region (typically
    /// derived from the manifest's `session-cold-spare` role assignment).
    /// When [#onHostLost] fires for the active host, the policy
    /// automatically rebinds to the cold-spare if one is configured.
    ///
    /// @param storeArg the CAS-able session-binding store
    /// @param auditArg the audit mirror that records bind events
    /// @param coldSpareLookupArg resolves a region to its configured cold-spare host id
    public SessionFailoverPolicy(final SessionBindingStore storeArg,
                                   final AuditMirror auditArg,
                                   final java.util.function.Function<String, Optional<String>> coldSpareLookupArg) {
        this.store = storeArg;
        this.audit = auditArg;
        this.coldSpareLookup = coldSpareLookupArg;
    }

    /// Invoked by a host-state observer when a host's TTL'd
    /// `HostStateReport` expires in etcd (i.e. the agent stopped
    /// reporting, typically because the host was lost). If the lost
    /// host is the currently-bound active session host for the named
    /// region AND a cold-spare is configured for the region, the
    /// policy rebinds to the cold-spare automatically. Emits a
    /// `policy:auto-session-failover` audit record.
    ///
    /// Returns the new binding (rebound to the cold-spare) or empty if
    /// no rebind was needed (the lost host wasn't active for the
    /// region, or no cold-spare is configured).
    ///
    /// The caller provides the region because v1's
    /// [SessionBindingStore] does not expose a list-all-bindings
    /// surface; the host-state observer derives the region from the
    /// manifest or from per-host config.
    ///
    /// @param hostId the host that was lost
    /// @param region the region the lost host may be active for
    /// @return the new cold-spare binding, or empty if no rebind was needed
    public Optional<SessionBinding> onHostLost(final String hostId, final String region) {
        Optional<SessionBinding> current = currentBinding(region);
        if (current.isEmpty() || !current.get().activeHostId().equals(hostId)) {
            return Optional.empty();
        }
        Optional<String> coldSpare = coldSpareLookup.apply(region);
        if (coldSpare.isEmpty() || coldSpare.get().equals(hostId)) {
            LOG.warn("Active session host {} lost in region {}, but no usable cold-spare configured",
                hostId, region);
            return Optional.empty();
        }
        LOG.info("Active session host {} lost; auto-rebinding region {} to cold-spare {}",
            hostId, region, coldSpare.get());
        return Optional.of(requestBind(region, coldSpare.get(),
            "policy:auto-session-failover"));
    }

    /// Writes the binding for `region` to name `newActiveHostId`.
    /// Returns the binding that was written. Throws on CAS conflict
    /// (caller may retry with a fresh read).
    ///
    /// @param region the region to bind
    /// @param newActiveHostId the host to make active for the region
    /// @param operator the operator or policy initiating the bind
    /// @return the binding that was written
    public SessionBinding requestBind(final String region,
                                        final String newActiveHostId,
                                        final String operator) {
        return requestBind(region, 1, newActiveHostId, operator);
    }

    /// T-0522 (ADR 057, section 6): writes the binding of one gateway of `region`.
    ///
    /// @param region the region to bind
    /// @param gateway the gateway, from 1
    /// @param newActiveHostId the host to make active for the gateway
    /// @param operator the operator or policy initiating the bind
    /// @return the binding that was written
    public SessionBinding requestBind(final String region, final int gateway,
                                        final String newActiveHostId,
                                        final String operator) {
        Optional<BindingWithRevision> existing = store.read(region, gateway);
        long expectedRev = existing.map(BindingWithRevision::modRevision).orElse(0L);
        SessionBinding next = new SessionBinding(
            region, newActiveHostId, System.currentTimeMillis(), operator);

        Optional<Long> rev = store.compareAndWrite(next, expectedRev, gateway);
        if (rev.isEmpty()) {
            emitAudit(next, AuditRecord.Outcome.FAILED,
                "CAS conflict — another coordinator wrote the binding concurrently");
            throw new IllegalStateException(
                "SESSION_BIND_CONFLICT — another coordinator wrote region "
                + region + " concurrently; retry after reading current binding");
        }
        emitAudit(next, AuditRecord.Outcome.OK, null);
        LOG.info("Session binding for region {} is now host {} (operator={})",
            region, newActiveHostId, operator);
        return next;
    }

    /// T-0522 (ADR 057, section 6): at a deploy, replaces a gateway's binding that names a host that
    /// is no longer one of that gateway's session hosts with one that names the gateway's active (a
    /// compare-and-set), so that a manifest that swaps a spare's host does not leave order entry
    /// waiting for an operator. A binding that names one of the gateway's hosts, or none, is left.
    ///
    /// @param region the region
    /// @param gateway the gateway, from 1
    /// @param hosts the gateway's session hosts in the new manifest
    /// @param activeHost the gateway's `session-active` host
    /// @return whether the binding was replaced
    public boolean replaceIfStale(final String region, final int gateway, final java.util.Set<String> hosts,
            final String activeHost) {
        Optional<BindingWithRevision> existing = store.read(region, gateway);
        if (existing.isEmpty() || hosts.contains(existing.get().binding().activeHostId())) {
            return false;
        }
        SessionBinding next = new SessionBinding(region, activeHost, System.currentTimeMillis(), "deploy");
        boolean replaced = store.compareAndWrite(next, existing.get().modRevision(), gateway).isPresent();
        emitAudit(next, replaced ? AuditRecord.Outcome.OK : AuditRecord.Outcome.FAILED, replaced ? null
            : "CAS conflict replacing the stale binding of " + existing.get().binding().activeHostId());
        LOG.info("Session binding of region {} gateway {} named {}, no longer one of its hosts: {}", region, gateway,
            existing.get().binding().activeHostId(), replaced ? "now " + activeHost : "not replaced (CAS conflict)");
        return replaced;
    }

    /// T-0522 (ADR 057, section 6): at a manifest's apply, each gateway's binding that names a host no
    /// longer among its session hosts is replaced with its active ([#replaceIfStale]).
    ///
    /// @param manifest the manifest being applied
    public void replaceStaleBindings(final DeploymentManifest manifest) {
        for (int gateway = 1; gateway <= manifest.gateways(); gateway++) {
            java.util.Set<String> hosts = new java.util.HashSet<>();
            String active = null;
            for (final HostSpec host : manifest.hosts()) {
                boolean spare = host.hasRole(RoleSpec.SESSION_COLD_SPARE);
                boolean own = host.gatewayOrDefault() == gateway;
                if (own && host.hasRole(RoleSpec.SESSION_ACTIVE)) {
                    active = host.id();
                }
                if (own && (spare || host.hasRole(RoleSpec.SESSION_ACTIVE))) {
                    hosts.add(host.id());
                }
            }
            if (active != null) {
                replaceIfStale(manifest.region(), gateway, hosts, active);
            }
        }
    }

    /// Returns the current binding for the region.
    ///
    /// @param region the region to query
    /// @return the region's current binding, or empty if none exists
    public Optional<SessionBinding> currentBinding(final String region) {
        return currentBinding(region, 1);
    }

    /// T-0522: returns the current binding of one gateway of the region.
    ///
    /// @param region the region to query
    /// @param gateway the gateway, from 1
    /// @return the gateway's current binding, or empty if none exists
    public Optional<SessionBinding> currentBinding(final String region, final int gateway) {
        return store.read(region, gateway).map(BindingWithRevision::binding);
    }

    private void emitAudit(final SessionBinding b, final AuditRecord.Outcome outcome,
            final @Nullable String error) {
        audit.append(new AuditRecord(
            recordId(),
            AuditRecord.EventType.PHASE_TRANSITION,
            b.boundByOperator(),
            Map.of(
                "kind", "cold-spare-bind",
                "region", b.region(),
                "newActiveHost", b.activeHostId()),
            "session bind for region " + b.region() + " → " + b.activeHostId(),
            outcome,
            error,
            b.boundAtEpochMillis()));
    }

    private static String recordId() {
        return System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}

/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.orchestrator.deploy.DeployDriver;
import com.soliscode.market.orchestrator.deploy.DeployHandle;
import com.soliscode.market.orchestrator.etcd.EtcdManifestStore;
import com.soliscode.market.orchestrator.failover.FailoverPolicy;
import com.soliscode.market.orchestrator.failover.ShardFailoverHandler;
import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.ManifestValidator;
import com.soliscode.market.orchestrator.manifest.ObservabilitySpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.manifest.SecretsSpec;
import com.soliscode.market.orchestrator.manifest.TopologyKind;
import com.soliscode.market.orchestrator.marketdata.MarketDataLayer;
import com.soliscode.market.orchestrator.marketdata.MarketDataSlotBinder;
import com.soliscode.market.orchestrator.migration.InstrumentMigrator;
import com.soliscode.market.orchestrator.session.SessionFailoverPolicy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Unit tests for [CoordinatorRestApi#applyManifest] and the validation of its request bodies.
@Tag("unit")
class CoordinatorRestApiApplyManifestTest {

    private static final DeploymentManifest PREVIOUS = manifest(1);
    private static final DeploymentManifest NEXT = manifest(2);

    private final DeployDriver deployDriver = mock(DeployDriver.class);
    private final ManifestValidator validator = mock(ManifestValidator.class);
    private final EtcdManifestStore manifestStore = mock(EtcdManifestStore.class);
    private final MarketDataLayer layer = mock(MarketDataLayer.class);
    private final CoordinatorRestApi api = new CoordinatorRestApi(deployDriver, mock(ShardFailoverHandler.class),
        mock(FailoverPolicy.class), mock(InstrumentMigrator.class), validator, mock(SessionFailoverPolicy.class),
        mock(HostDrainer.class), manifestStore, mock(MarketDataSlotBinder.class), layer);

    @Test
    @DisplayName("an invalid manifest is refused with its errors and is not recorded")
    void anInvalidManifestIsRefused() {
        when(validator.validate(NEXT)).thenReturn(ManifestValidator.ValidationResult.errors(List.of("bad host")));
        ResponseEntity<Map<String, Object>> resp = apply(null);
        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(resp.getBody()).containsEntry("error", "manifest_invalid").containsEntry("errors",
            List.of("bad host"));
        verify(manifestStore, never()).compareAndWrite(any(), anyLong());
    }

    @Test
    @DisplayName("a manifest that would leave a market-data participant without its slot is refused")
    void aScaleDownThatStrandsAParticipantIsRefused() {
        valid();
        when(manifestStore.read()).thenReturn(Optional.of(new EtcdManifestStore.ManifestWithRevision(PREVIOUS, 5L)));
        when(layer.refusals(PREVIOUS, NEXT)).thenReturn(List.of("MD4 is assigned slot 3"));
        ResponseEntity<Map<String, Object>> resp = apply(null);
        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(resp.getBody()).containsEntry("errors", List.of("MD4 is assigned slot 3"));
        verify(manifestStore, never()).compareAndWrite(any(), anyLong());
    }

    @Test
    @DisplayName("T-0522: a manifest whose gateways' ports would not fit is refused before it is recorded")
    void aManifestWhosePortsDoNotFitIsRefused() {
        valid();
        when(manifestStore.read()).thenReturn(Optional.empty());
        when(layer.refusals(null, NEXT)).thenReturn(List.of());
        when(deployDriver.problems(NEXT)).thenReturn(List.of("host-2:session-active would get port 70001"));
        ResponseEntity<Map<String, Object>> resp = apply(null);
        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(resp.getBody()).containsEntry("errors", List.of("host-2:session-active would get port 70001"));
        verify(manifestStore, never()).compareAndWrite(any(), anyLong());
    }

    @Test
    @DisplayName("a manifest recorded concurrently by another coordinator is a conflict")
    void aConcurrentRecordIsAConflict() {
        valid();
        when(manifestStore.read()).thenReturn(Optional.empty());
        when(layer.refusals(null, NEXT)).thenReturn(List.of());
        when(manifestStore.compareAndWrite(NEXT, 0L)).thenReturn(Optional.empty());
        ResponseEntity<Map<String, Object>> resp = apply(null);
        assertThat(resp.getStatusCode().value()).isEqualTo(409);
        assertThat(resp.getBody()).containsEntry("error", "manifest_changed");
        verify(deployDriver, never()).startDeploy(any(), any(), any());
    }

    @Test
    @DisplayName("a first manifest is recorded and every role it names is deployed")
    void aFirstManifestIsDeployed() {
        valid();
        when(manifestStore.read()).thenReturn(Optional.empty());
        when(layer.refusals(null, NEXT)).thenReturn(List.of());
        when(manifestStore.compareAndWrite(NEXT, 0L)).thenReturn(Optional.of(1L));
        when(deployDriver.startDeploy(NEXT, "alice", Set.of(RoleSpec.MARKET_DATA))).thenReturn(handle("d-1"));
        ResponseEntity<Map<String, Object>> resp = apply(List.of("market-data"));
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody()).isEqualTo(Map.of("deployId", "d-1"));
    }

    @Test
    @DisplayName("a manifest naming some roles deploys those, over the recorded revision")
    void someRolesAreDeployed() {
        valid();
        when(manifestStore.read()).thenReturn(Optional.of(new EtcdManifestStore.ManifestWithRevision(PREVIOUS, 5L)));
        when(layer.refusals(PREVIOUS, NEXT)).thenReturn(List.of());
        when(manifestStore.compareAndWrite(NEXT, 5L)).thenReturn(Optional.of(6L));
        when(deployDriver.startDeploy(NEXT, "alice", Set.of(RoleSpec.AUDIT, RoleSpec.RFQ_ACTIVE)))
            .thenReturn(handle("d-2"));
        assertThat(apply(List.of("audit", "rfq-active")).getBody()).isEqualTo(Map.of("deployId", "d-2"));
    }

    @Test
    @DisplayName("resizing the market-data layer stops the dropped processes and deploys only the new ones")
    @SuppressWarnings("unchecked")
    void resizingTheLayerDeploysOnlyTheNewProcesses() {
        valid();
        when(manifestStore.read()).thenReturn(Optional.of(new EtcdManifestStore.ManifestWithRevision(PREVIOUS, 5L)));
        when(layer.refusals(PREVIOUS, NEXT)).thenReturn(List.of());
        when(manifestStore.compareAndWrite(NEXT, 5L)).thenReturn(Optional.of(6L));
        when(layer.stopRemoved(PREVIOUS, NEXT)).thenReturn(1);
        when(layer.added(PREVIOUS, NEXT)).thenReturn(Set.of("h1:market-data-4"));
        when(deployDriver.startDeploy(eq(NEXT), eq("alice"), eq(Set.of(RoleSpec.MARKET_DATA)), any()))
            .thenReturn(handle("d-3"));

        assertThat(apply(List.of("market-data")).getBody()).isEqualTo(Map.of("deployId", "d-3", "stopped", 1));
        ArgumentCaptor<Predicate<String>> include = ArgumentCaptor.forClass(Predicate.class);
        verify(deployDriver).startDeploy(eq(NEXT), eq("alice"), eq(Set.of(RoleSpec.MARKET_DATA)), include.capture());
        assertThat(include.getValue().test("h1:market-data-4")).isTrue();
        assertThat(include.getValue().test("h1:market-data-0")).isFalse();
    }

    @Test
    @DisplayName("shrinking the market-data layer only stops the dropped processes")
    void shrinkingTheLayerOnlyStops() {
        valid();
        when(manifestStore.read()).thenReturn(Optional.of(new EtcdManifestStore.ManifestWithRevision(PREVIOUS, 5L)));
        when(layer.refusals(PREVIOUS, NEXT)).thenReturn(List.of());
        when(manifestStore.compareAndWrite(NEXT, 5L)).thenReturn(Optional.of(6L));
        when(layer.stopRemoved(PREVIOUS, NEXT)).thenReturn(2);
        when(layer.added(PREVIOUS, NEXT)).thenReturn(Set.of());
        assertThat(apply(List.of("market-data")).getBody()).isEqualTo(Map.of("deployId", "", "stopped", 2));
        verify(deployDriver, never()).startDeploy(any(), any(), any(), any());
    }

    @Test
    @DisplayName("the request bodies refuse missing fields")
    void requestBodiesAreValidated() {
        rejects(() -> new CoordinatorRestApi.ApplyManifestRequest(null, "op", null), "manifest required");
        rejects(() -> new CoordinatorRestApi.ApplyManifestRequest(NEXT, null, null), "operator required");
        rejects(() -> new CoordinatorRestApi.ApplyManifestRequest(NEXT, " ", null), "operator required");
        assertThat(new CoordinatorRestApi.ApplyManifestRequest(NEXT, "op", null).roles()).isEmpty();

        rejects(() -> new CoordinatorRestApi.MigrationRequest(0, 0, 1, "OPERATOR", "op"),
            "instrumentId must be positive");
        rejects(() -> new CoordinatorRestApi.MigrationRequest(1, 0, 1, null, "op"), "reason required");
        rejects(() -> new CoordinatorRestApi.MigrationRequest(1, 0, 1, "OPERATOR", null), "operator required");
        rejects(() -> new CoordinatorRestApi.MigrationRequest(1, 0, 1, "OPERATOR", ""), "operator required");
        assertThat(new CoordinatorRestApi.MigrationRequest(1, 0, 1, "OPERATOR", "op").instrumentId()).isEqualTo(1);

        rejects(() -> new CoordinatorRestApi.SessionBindRequest(null, "h", "op"), "region required");
        rejects(() -> new CoordinatorRestApi.SessionBindRequest(" ", "h", "op"), "region required");
        rejects(() -> new CoordinatorRestApi.SessionBindRequest("r", null, "op"), "activeHostId required");
        rejects(() -> new CoordinatorRestApi.SessionBindRequest("r", "", "op"), "activeHostId required");
        rejects(() -> new CoordinatorRestApi.SessionBindRequest("r", "h", null), "operator required");
        rejects(() -> new CoordinatorRestApi.SessionBindRequest("r", "h", " "), "operator required");
        assertThat(new CoordinatorRestApi.SessionBindRequest("r", "h", "op").activeHostId()).isEqualTo("h");
    }

    private ResponseEntity<Map<String, Object>> apply(final List<String> roles) {
        return api.applyManifest(new CoordinatorRestApi.ApplyManifestRequest(NEXT, "alice", roles));
    }

    private void valid() {
        when(validator.validate(NEXT)).thenReturn(ManifestValidator.ValidationResult.ok());
    }

    private static DeployHandle handle(final String deployId) {
        return new DeployHandle(deployId, id -> null, () -> { });
    }

    private static DeploymentManifest manifest(final int version) {
        return new DeploymentManifest(version, TopologyKind.B, "r", new ArtifactSpec("/a.jar", "/o.yml"),
            List.of(new HostSpec("h1", "10.0.0.1", List.of(RoleSpec.AUDIT))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/s"), new ObservabilitySpec(15, null));
    }

    private static void rejects(final ThrowingCallable construct, final String message) {
        assertThatThrownBy(construct).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}

package com.soliscode.market.orchestrator.coordinator;

import java.util.List;
import java.util.function.Function;
import java.util.function.IntFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;

import com.soliscode.market.api.BookSnapshotProvider;
import com.soliscode.market.api.InstrumentEventStream;
import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.deploy.DeployDriver;
import com.soliscode.market.orchestrator.deploy.DeployPreconditionGate;
import com.soliscode.market.orchestrator.deploy.DeployStateMachine;
import com.soliscode.market.orchestrator.deploy.DeployStateStore;
import com.soliscode.market.orchestrator.deploy.DeployStatus;
import com.soliscode.market.orchestrator.deploy.DeployStepRecord;
import com.soliscode.market.orchestrator.etcd.EtcdAuditMirror;
import com.soliscode.market.orchestrator.etcd.EtcdCoordinatorLease;
import com.soliscode.market.orchestrator.etcd.EtcdDeployStateStore;
import com.soliscode.market.orchestrator.etcd.EtcdHandoffStore;
import com.soliscode.market.orchestrator.etcd.EtcdHostStateStore;
import com.soliscode.market.orchestrator.etcd.EtcdManifestStore;
import com.soliscode.market.orchestrator.etcd.EtcdMigrationStore;
import com.soliscode.market.orchestrator.etcd.EtcdSessionBindingStore;
import com.soliscode.market.orchestrator.etcd.EtcdWorkerReportStore;
import com.soliscode.market.orchestrator.failover.EtcdLeaseObserver;
import com.soliscode.market.orchestrator.failover.FailoverPolicy;
import com.soliscode.market.orchestrator.failover.FailoverRegistry;
import com.soliscode.market.orchestrator.failover.LeaseObserver;
import com.soliscode.market.orchestrator.failover.ShardFailoverConfig;
import com.soliscode.market.orchestrator.failover.ShardFailoverHandler;
import com.soliscode.market.orchestrator.handoff.SeqNumFencedHandoff;
import com.soliscode.market.orchestrator.handoff.WorkerReportStore;
import com.soliscode.market.orchestrator.host.HostStateStore;
import com.soliscode.market.orchestrator.manifest.ManifestValidator;
import com.soliscode.market.orchestrator.migration.InstrumentMigrator;
import com.soliscode.market.orchestrator.migration.InstrumentMigrator.InstrumentTradabilityCheck;
import com.soliscode.market.orchestrator.migration.MigrationRecord;
import com.soliscode.market.orchestrator.session.SessionBindingStore;
import com.soliscode.market.orchestrator.session.SessionFailoverPolicy;

import io.etcd.jetcd.Client;

/// Coordinator-side orchestrator entry point.
///
/// One instance per region. Owns the manifest, the deploy/migration
/// state machines, the failover policy, and the session-binding store.
/// Exposes [CoordinatorRestApi] over HTTP for the `orchestrator` CLI to
/// drive deploys, migrations, drains, and session binds.
///
/// **High-availability**: a standby coordinator runs in parallel with
/// the active and competes for [EtcdCoordinatorLease]; on active loss
/// the standby acquires the lease and starts driving. v1 wires the
/// lease but does not gate the REST surface on lease ownership — both
/// instances respond, with the etcd CAS semantics in each store
/// preventing split-brain writes. Phase 8 hardening can add a
/// lease-aware HTTP filter that 503s on the standby.
///
/// **Component scope**: every collaborator landed in Phases 1–8a lives
/// here. The migration path is wired with no-op `BookSnapshotProvider`
/// / `InstrumentEventStream` stubs since the real matching-side impls
/// are deferred to T-0092; the failover registry is wired empty for
/// Topology B (single shard, no shard-level failover) and is populated
/// at runtime from the loaded manifest in Topology C+.
@SpringBootApplication
@EnableConfigurationProperties(CoordinatorProperties.class)
public class OrchestratorCoordinatorApplication {

    private static final Logger log = LoggerFactory.getLogger(OrchestratorCoordinatorApplication.class);

    public static void main(final String[] args) {
        SpringApplication.run(OrchestratorCoordinatorApplication.class, args);
    }

    // ---- etcd client + stores -------------------------------------

    @Bean(destroyMethod = "close")
    public Client etcdClient(final CoordinatorProperties props) {
        return Client.builder()
            .endpoints(props.etcdEndpoints().split(","))
            .build();
    }

    @Bean
    public EtcdManifestStore manifestStore(final Client client, final CoordinatorProperties props) {
        return new EtcdManifestStore(client, props.etcdManifestKey());
    }

    @Bean
    public DeployStateStore deployStateStore(final Client client, final CoordinatorProperties props) {
        return new EtcdDeployStateStore(client, props.etcdDeploysKeyPrefix());
    }

    @Bean
    public EtcdMigrationStore migrationStore(final Client client, final CoordinatorProperties props) {
        return new EtcdMigrationStore(client, props.etcdMigrationsKeyPrefix());
    }

    @Bean
    public SessionBindingStore sessionBindingStore(final Client client, final CoordinatorProperties props) {
        return new EtcdSessionBindingStore(client, props.etcdSessionBindingsKeyPrefix());
    }

    @Bean
    public HostStateStore hostStateStore(final Client client, final CoordinatorProperties props) {
        return new EtcdHostStateStore(client, props.etcdHostsKeyPrefix(), props.etcdHostsTtlSeconds());
    }

    @Bean
    public WorkerReportStore workerReportStore(final Client client) {
        return new EtcdWorkerReportStore(client);
    }

    @Bean
    public EtcdHandoffStore handoffStore(final Client client, final CoordinatorProperties props) {
        return new EtcdHandoffStore(client, props.etcdLeaseKeyPath() + "/handoff");
    }

    @Bean
    public AuditMirror auditMirror(final Client client, final CoordinatorProperties props) {
        return new EtcdAuditMirror(client, props.etcdAuditKeyPrefix());
    }

    // ---- coordinator lease ----------------------------------------

    @Bean(destroyMethod = "close")
    public EtcdCoordinatorLease coordinatorLease(final Client client, final CoordinatorProperties props) {
        return new EtcdCoordinatorLease(client, props.etcdLeaseKeyPath(), props.leaseTtlSeconds());
    }

    @Bean
    public CoordinatorLeaseManager coordinatorLeaseManager(final EtcdCoordinatorLease lease,
                                                              final CoordinatorProperties props) {
        return new CoordinatorLeaseManager(
            lease,
            props.coordinatorId(),
            props.leaseTtlSeconds(),
            () -> log.info("Coordinator {} acquired lease", props.coordinatorId()),
            () -> log.warn("Coordinator {} lost lease", props.coordinatorId()));
    }

    // ---- deploy path ----------------------------------------------

    @Bean
    public DeployStateMachine deployStateMachine() {
        return new DeployStateMachine();
    }

    @Bean
    public DeployPreconditionGate deployPreconditionGate(final CoordinatorProperties props) {
        return DeployPreconditionGate.defaultGate(
            props.warmStabilitySeconds(),
            props.minEtcdQuorum());
    }

    @Bean
    public AgentClient agentClient(final CoordinatorProperties props,
                                     final EtcdManifestStore manifestStore) {
        Function<String, String> baseUrlFor = hostId -> manifestStore.read()
            .map(EtcdManifestStore.ManifestWithRevision::manifest)
            .flatMap(m -> m.hosts().stream()
                .filter(h -> h.id().equals(hostId))
                .findFirst())
            .map(h -> props.agentBaseUrlPattern().replace("{address}", h.address()))
            .orElseThrow(() -> new IllegalStateException(
                "No address known for host " + hostId + " — manifest missing or host not declared"));
        return new HttpAgentClient(baseUrlFor, props.agentBearerToken() == null
            ? "" : props.agentBearerToken());
    }

    @Bean
    public DeployDriver.HostResolver hostResolver(final EtcdManifestStore manifestStore,
                                                     final CoordinatorProperties props) {
        return new ManifestHostResolver(
            () -> manifestStore.read().map(EtcdManifestStore.ManifestWithRevision::manifest),
            props.transportRoot());
    }

    @Bean
    public DeployDriver.ContextProvider contextProvider(final HostStateStore hostStore,
                                                          final CoordinatorProperties props,
                                                          final EtcdMigrationStore migrationStore) {
        return step -> new DeployPreconditionGate.DeployContext(
            step.deployId(),
            step.processId(),
            step.state(),
            ageNanos(step),
            props.minEtcdQuorum(),
            hostStore.read(hostIdOf(step.processId())).isPresent(),
            migrationsTargetingHost(migrationStore, hostIdOf(step.processId())));
    }

    @Bean
    public DeployDriver deployDriver(final DeployStateStore stateStore,
                                       final AgentClient agent,
                                       final DeployStateMachine stateMachine,
                                       final DeployPreconditionGate gate,
                                       final DeployDriver.ContextProvider contextProvider,
                                       final DeployDriver.HostResolver hostResolver) {
        return new DeployDriver(stateStore, agent, stateMachine, gate, contextProvider, hostResolver);
    }

    @Bean
    public ManifestValidator manifestValidator() {
        return new ManifestValidator();
    }

    // ---- failover path --------------------------------------------

    @Bean
    public FailoverRegistry failoverRegistry() {
        // v1: empty registry. Topology B has one matching shard but the
        // smoke test does not exercise failover; T-0092's
        // FailoverRtoSystemTest populates this from the manifest.
        return new FailoverRegistry(List.<ShardFailoverConfig>of());
    }

    @Bean(destroyMethod = "close")
    public LeaseObserver leaseObserver(final Client client, final FailoverRegistry registry) {
        return new EtcdLeaseObserver(client, registry);
    }

    @Bean
    public IntFunction<SeqNumFencedHandoff> handoffForShard(final EtcdHandoffStore handoffStore) {
        return shardId -> new SeqNumFencedHandoff(handoffStore);
    }

    @Bean
    public ShardFailoverHandler shardFailoverHandler(final FailoverRegistry registry,
                                                       final IntFunction<SeqNumFencedHandoff> handoffForShard,
                                                       final WorkerReportStore reportStore,
                                                       final AuditMirror auditMirror,
                                                       final CoordinatorProperties props) {
        return new ShardFailoverHandler(registry, handoffForShard, reportStore, auditMirror,
            props.handoffPhaseTimeout());
    }

    @Bean
    public FailoverPolicy failoverPolicy(final FailoverRegistry registry,
                                            final LeaseObserver observer,
                                            final ShardFailoverHandler handler) {
        return new FailoverPolicy(registry, observer, handler);
    }

    // ---- migration path (stub providers; real impls land in T-0092) -

    @Bean
    public BookSnapshotProvider bookSnapshotProvider() {
        return instrumentId -> {
            throw new UnsupportedOperationException(
                "BookSnapshotProvider not wired in v1 — real impl lands in T-0092");
        };
    }

    @Bean
    public InstrumentEventStream instrumentEventStream() {
        return new InstrumentEventStream() {
            @Override
            public Subscription subscribe(final int instrumentId, final EventConsumer consumer) {
                throw new UnsupportedOperationException(
                    "InstrumentEventStream not wired in v1 — real impl lands in T-0092");
            }
            @Override public void close() { /* no-op */ }
        };
    }

    @Bean
    public InstrumentTradabilityCheck instrumentTradabilityCheck() {
        // v1: all instruments tradable. Real check consults the
        // session layer's MarketStateManager (deferred wiring).
        return instrumentId -> true;
    }

    @Bean
    public InstrumentMigrator instrumentMigrator(final EtcdMigrationStore migrationStore,
                                                   final EtcdHandoffStore handoffStore,
                                                   final WorkerReportStore reportStore,
                                                   final BookSnapshotProvider snapshotProvider,
                                                   final InstrumentEventStream eventStream,
                                                   final AuditMirror auditMirror,
                                                   final InstrumentTradabilityCheck tradabilityCheck,
                                                   final CoordinatorProperties props) {
        InstrumentMigrator.Settings settings = new InstrumentMigrator.Settings(
            props.migrationCatchUpGapThreshold(),
            props.migrationSubscribeForwarderLagAbortThreshold(),
            props.migrationPhasePollInterval(),
            props.migrationPhaseTimeout());
        return new InstrumentMigrator(
            migrationStore,
            new SeqNumFencedHandoff(handoffStore),
            reportStore,
            snapshotProvider,
            eventStream,
            auditMirror,
            tradabilityCheck,
            settings);
    }

    // ---- session + drain ------------------------------------------

    @Bean
    public SessionFailoverPolicy sessionFailoverPolicy(final SessionBindingStore store,
                                                          final AuditMirror audit) {
        return new SessionFailoverPolicy(store, audit);
    }

    @Bean
    public HostDrainer hostDrainer(final HostStateStore hostStore, final AgentClient agent, final AuditMirror audit) {
        return new HostDrainer(hostStore, agent, audit);
    }

    // ---- startup -------------------------------------------------

    /// Resume non-terminal deploys on coordinator startup (Rule CRD-4).
    @EventListener(ApplicationReadyEvent.class)
    public void resumeInFlightDeploysOnStartup(final ApplicationReadyEvent event) {
        DeployDriver driver = event.getApplicationContext().getBean(DeployDriver.class);
        DeployStateStore store = event.getApplicationContext().getBean(DeployStateStore.class);
        List<String> candidateDeployIds = store.listDeployIds();
        if (candidateDeployIds.isEmpty()) {
            log.info("No in-flight deploys to resume");
            return;
        }
        List<DeployStatus> resumed = driver.resumeInFlightDeploys(candidateDeployIds);
        log.info("Resumed {} in-flight deploy(s) on startup", resumed.size());
    }

    // ---- helpers --------------------------------------------------

    private static String hostIdOf(final String processId) {
        int sep = processId.indexOf(':');
        return sep > 0 ? processId.substring(0, sep) : processId;
    }

    private static long ageNanos(final DeployStepRecord step) {
        long startedAtNs = step.startedAtNs();
        return startedAtNs > 0 ? System.nanoTime() - startedAtNs : 0L;
    }

    private static boolean migrationsTargetingHost(final EtcdMigrationStore store, final String hostId) {
        // v1: conservative — flag the host as "has migration in progress"
        // if any open migration exists. MigrationRecord carries shard ids
        // not host ids, so we'd need a manifest lookup to do per-host
        // filtering; T-0092 / Phase 8 hardening tightens this.
        return store.readAll().stream()
            .map(MigrationRecord::phase)
            .anyMatch(p -> p != MigrationRecord.Phase.DONE && p != MigrationRecord.Phase.ABORTED);
    }
}

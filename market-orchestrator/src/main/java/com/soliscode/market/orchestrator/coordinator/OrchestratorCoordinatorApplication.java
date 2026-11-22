/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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

import com.soliscode.market.orchestrator.agentclient.AgentClient;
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
import com.soliscode.market.orchestrator.etcd.EtcdMigrationProgressReader;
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
import com.soliscode.market.orchestrator.marketdata.EtcdMarketDataSlotStore;
import com.soliscode.market.orchestrator.marketdata.MarketDataLayer;
import com.soliscode.market.orchestrator.marketdata.MarketDataParticipants;
import com.soliscode.market.orchestrator.marketdata.MarketDataSlotBinder;
import com.soliscode.market.orchestrator.marketdata.MarketDataSlotStore;
import com.soliscode.market.orchestrator.migration.InstrumentMigrator;
import com.soliscode.market.orchestrator.migration.InstrumentMigrator.InstrumentTradabilityCheck;
import com.soliscode.market.orchestrator.migration.MigrationRecord;
import com.soliscode.market.orchestrator.migration.VenueMigration;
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
/// here. The migration path follows the venue's own moves between shards
/// (ADR 041, "Migration": [VenueMigration] reads the session process's
/// progress from etcd); the failover registry is wired empty for
/// Topology B (single shard, no shard-level failover) and is populated
/// at runtime from the loaded manifest in Topology C+.
@SpringBootApplication
@EnableConfigurationProperties(CoordinatorProperties.class)
public class OrchestratorCoordinatorApplication {

    private static final Logger LOG = LoggerFactory.getLogger(OrchestratorCoordinatorApplication.class);

    /// Creates the coordinator application bean definitions holder.
    public OrchestratorCoordinatorApplication() {
    }

    /// Boots the coordinator-side orchestrator.
    ///
    /// @param args the command-line arguments
    public static void main(final String[] args) {
        SpringApplication.run(OrchestratorCoordinatorApplication.class, args);
    }

    // ---- etcd client + stores -------------------------------------

    /// Builds the shared jetcd client from the configured endpoints.
    ///
    /// @param props the coordinator configuration
    /// @return the jetcd client bean
    @Bean(destroyMethod = "close")
    public Client etcdClient(final CoordinatorProperties props) {
        return Client.builder()
            .endpoints(props.etcdEndpoints().split(","))
            .build();
    }

    /// Builds the etcd-backed manifest store.
    ///
    /// @param client the jetcd client
    /// @param props the coordinator configuration
    /// @return the manifest store bean
    @Bean
    public EtcdManifestStore manifestStore(final Client client, final CoordinatorProperties props) {
        return new EtcdManifestStore(client, props.etcdManifestKey());
    }

    /// Builds the etcd-backed deploy state store.
    ///
    /// @param client the jetcd client
    /// @param props the coordinator configuration
    /// @return the deploy state store bean
    @Bean
    public DeployStateStore deployStateStore(final Client client, final CoordinatorProperties props) {
        return new EtcdDeployStateStore(client, props.etcdDeploysKeyPrefix());
    }

    /// Builds the etcd-backed migration store.
    ///
    /// @param client the jetcd client
    /// @param props the coordinator configuration
    /// @return the migration store bean
    @Bean
    public EtcdMigrationStore migrationStore(final Client client, final CoordinatorProperties props) {
        return new EtcdMigrationStore(client, props.etcdMigrationsKeyPrefix());
    }

    /// Builds the etcd-backed session-binding store.
    ///
    /// @param client the jetcd client
    /// @param props the coordinator configuration
    /// @return the session-binding store bean
    @Bean
    public SessionBindingStore sessionBindingStore(final Client client, final CoordinatorProperties props) {
        return new EtcdSessionBindingStore(client, props.etcdSessionBindingsKeyPrefix());
    }

    /// Builds the etcd-backed host-state store.
    ///
    /// @param client the jetcd client
    /// @param props the coordinator configuration
    /// @return the host-state store bean
    @Bean
    public HostStateStore hostStateStore(final Client client, final CoordinatorProperties props) {
        return new EtcdHostStateStore(client, props.etcdHostsKeyPrefix(), props.etcdHostsTtlSeconds());
    }

    /// Builds the etcd-backed worker-report store.
    ///
    /// @param client the jetcd client
    /// @return the worker-report store bean
    @Bean
    public WorkerReportStore workerReportStore(final Client client) {
        return new EtcdWorkerReportStore(client);
    }

    /// Builds the etcd-backed handoff store.
    ///
    /// @param client the jetcd client
    /// @param props the coordinator configuration
    /// @return the handoff store bean
    @Bean
    public EtcdHandoffStore handoffStore(final Client client, final CoordinatorProperties props) {
        return new EtcdHandoffStore(client, props.etcdLeaseKeyPath() + "/handoff");
    }

    /// Builds the etcd-backed audit mirror.
    ///
    /// @param client the jetcd client
    /// @param props the coordinator configuration
    /// @return the audit mirror bean
    @Bean
    public AuditMirror auditMirror(final Client client, final CoordinatorProperties props) {
        return new EtcdAuditMirror(client, props.etcdAuditKeyPrefix());
    }

    // ---- coordinator lease ----------------------------------------

    /// Builds the etcd-backed coordinator leadership lease.
    ///
    /// @param client the jetcd client
    /// @param props the coordinator configuration
    /// @return the coordinator lease bean
    // T-0092: no destroy method. The primitive holds nothing to close (the lease is revoked by
    // `CoordinatorLeaseManager`, the client closed by its own bean); `destroyMethod = "close"`
    // named a method it does not have, and the coordinator could not start.
    @Bean(destroyMethod = "")
    public EtcdCoordinatorLease coordinatorLease(final Client client, final CoordinatorProperties props) {
        return new EtcdCoordinatorLease(client, props.etcdLeaseKeyPath(), props.leaseTtlSeconds());
    }

    /// Builds the lease manager that contends for and renews the coordinator lease.
    ///
    /// @param lease the coordinator lease primitive
    /// @param props the coordinator configuration
    /// @return the lease manager bean
    @Bean
    public CoordinatorLeaseManager coordinatorLeaseManager(final EtcdCoordinatorLease lease,
                                                              final CoordinatorProperties props) {
        return new CoordinatorLeaseManager(
            lease,
            props.coordinatorId(),
            props.leaseTtlSeconds(),
            () -> LOG.info("Coordinator {} acquired lease", props.coordinatorId()),
            () -> LOG.warn("Coordinator {} lost lease", props.coordinatorId()));
    }

    // ---- deploy path ----------------------------------------------

    /// Builds the deploy state machine.
    ///
    /// @return the deploy state machine bean
    @Bean
    public DeployStateMachine deployStateMachine() {
        return new DeployStateMachine();
    }

    /// Builds the default deploy precondition gate.
    ///
    /// @param props the coordinator configuration
    /// @return the precondition gate bean
    @Bean
    public DeployPreconditionGate deployPreconditionGate(final CoordinatorProperties props) {
        return DeployPreconditionGate.defaultGate(
            props.warmStabilitySeconds(),
            props.minEtcdQuorum());
    }

    /// Builds the HTTP agent client, resolving host addresses from the manifest.
    ///
    /// @param props the coordinator configuration
    /// @param manifestStore the manifest store used to resolve host addresses
    /// @return the agent client bean
    @Bean
    public AgentClient agentClient(final CoordinatorProperties props,
                                     final EtcdManifestStore manifestStore) {
        Function<String, String> baseUrlFor = hostId -> props.agentBaseUrls().containsKey(hostId)
            ? props.agentBaseUrls().get(hostId)
            : manifestStore.read()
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

    /// Builds the host resolver that derives launch commands from the manifest.
    ///
    /// @param manifestStore the manifest store used to resolve hosts and roles
    /// @param props the coordinator configuration
    /// @return the host resolver bean
    @Bean
    public DeployDriver.HostResolver hostResolver(final EtcdManifestStore manifestStore,
                                                     final CoordinatorProperties props) {
        return new ManifestHostResolver(
            () -> manifestStore.read().map(EtcdManifestStore.ManifestWithRevision::manifest),
            props.transportRoot(), props.aeronBasePort(), props.etcdEndpoints(),
            props.etcdSessionBindingsKeyPrefix(), props.etcdMigrationsKeyPrefix());
    }

    /// Builds the precondition-context provider for deploy advances.
    ///
    /// @param hostStore the host-state store consulted for agent health
    /// @param props the coordinator configuration
    /// @param migrationStore the migration store consulted for in-flight migrations
    /// @return the context provider bean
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
            anyMigrationOpen(migrationStore));
    }

    /// Builds the deploy driver over its collaborating beans.
    ///
    /// @param stateStore the deploy state store
    /// @param agent the agent client
    /// @param stateMachine the deploy state machine
    /// @param gate the precondition gate
    /// @param contextProvider the precondition-context provider
    /// @param hostResolver the host resolver
    /// @return the deploy driver bean
    @Bean
    public DeployDriver deployDriver(final DeployStateStore stateStore,
                                       final AgentClient agent,
                                       final DeployStateMachine stateMachine,
                                       final DeployPreconditionGate gate,
                                       final DeployDriver.ContextProvider contextProvider,
                                       final DeployDriver.HostResolver hostResolver) {
        return new DeployDriver(stateStore, agent, stateMachine, gate, contextProvider, hostResolver);
    }

    /// Builds the manifest validator.
    ///
    /// @return the manifest validator bean
    @Bean
    public ManifestValidator manifestValidator() {
        return new ManifestValidator();
    }

    // ---- failover path --------------------------------------------

    /// Builds the (initially empty) shard failover registry.
    ///
    /// @return the failover registry bean
    @Bean
    public FailoverRegistry failoverRegistry() {
        // v1: empty registry. Topology B has one matching shard but the
        // smoke test does not exercise failover; T-0092's
        // FailoverRtoSystemTest populates this from the manifest.
        return new FailoverRegistry(List.<ShardFailoverConfig>of());
    }

    /// Builds the etcd lease observer feeding the failover registry.
    ///
    /// @param client the jetcd client
    /// @param registry the failover registry updated on lease changes
    /// @return the lease observer bean
    @Bean(destroyMethod = "close")
    public LeaseObserver leaseObserver(final Client client, final FailoverRegistry registry) {
        return new EtcdLeaseObserver(client, registry);
    }

    /// Builds a factory producing a fenced-handoff driver per shard.
    ///
    /// @param handoffStore the handoff store shared by per-shard handoffs
    /// @return a function mapping a shard id to its handoff driver
    @Bean
    public IntFunction<SeqNumFencedHandoff> handoffForShard(final EtcdHandoffStore handoffStore) {
        return shardId -> new SeqNumFencedHandoff(handoffStore);
    }

    /// Builds the shard failover handler.
    ///
    /// @param registry the failover registry
    /// @param handoffForShard the per-shard handoff factory
    /// @param reportStore the worker-report store
    /// @param auditMirror the audit mirror
    /// @param props the coordinator configuration
    /// @return the shard failover handler bean
    @Bean
    public ShardFailoverHandler shardFailoverHandler(final FailoverRegistry registry,
                                                       final IntFunction<SeqNumFencedHandoff> handoffForShard,
                                                       final WorkerReportStore reportStore,
                                                       final AuditMirror auditMirror,
                                                       final CoordinatorProperties props) {
        return new ShardFailoverHandler(registry, handoffForShard, reportStore, auditMirror,
            props.handoffPhaseTimeout());
    }

    /// Builds the failover policy that watches shards and triggers failovers.
    ///
    /// @param registry the failover registry
    /// @param observer the lease observer
    /// @param handler the shard failover handler
    /// @return the failover policy bean
    @Bean
    public FailoverPolicy failoverPolicy(final FailoverRegistry registry,
                                            final LeaseObserver observer,
                                            final ShardFailoverHandler handler) {
        return new FailoverPolicy(registry, observer, handler);
    }

    // ---- migration path (ADR 041: the venue moves the instrument; T-0092) -

    /// The venue's progress on moving instruments between shards, as its migration agent writes
    /// it beside the migration records.
    ///
    /// @param client the jetcd client
    /// @param props the coordinator configuration
    /// @return the reader
    @Bean
    public EtcdMigrationProgressReader migrationProgressReader(final Client client,
                                                                final CoordinatorProperties props) {
        return new EtcdMigrationProgressReader(client, props.etcdMigrationsKeyPrefix());
    }

    /// The coordinator's view of a move the venue carries out: the snapshot provider, event
    /// stream and cut-over of [InstrumentMigrator] (ADR 041, "Migration").
    ///
    /// @param progressReader the venue's progress
    /// @param props the coordinator configuration
    /// @return the view
    @Bean
    public VenueMigration venueMigration(final EtcdMigrationProgressReader progressReader,
                                          final CoordinatorProperties props) {
        return new VenueMigration(progressReader::read, props.migrationPhasePollInterval(),
            props.migrationPhaseTimeout());
    }

    /// Builds the v1 always-tradable instrument tradability check.
    ///
    /// @return the tradability-check bean
    @Bean
    public InstrumentTradabilityCheck instrumentTradabilityCheck() {
        // v1: all instruments tradable. Real check consults the
        // session layer's MarketStateManager (deferred wiring).
        return instrumentId -> true;
    }

    /// Builds the instrument migrator over its collaborating beans.
    ///
    /// @param migrationStore the migration store
    /// @param handoffStore the handoff store
    /// @param reportStore the worker-report store
    /// @param venue the venue's migration: snapshot provider, event stream and cut-over
    /// @param auditMirror the audit mirror
    /// @param tradabilityCheck the tradability check
    /// @param props the coordinator configuration
    /// @return the instrument migrator bean
    @Bean
    public InstrumentMigrator instrumentMigrator(final EtcdMigrationStore migrationStore,
                                                   final EtcdHandoffStore handoffStore,
                                                   final WorkerReportStore reportStore,
                                                   final VenueMigration venue,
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
            venue,
            venue,
            auditMirror,
            tradabilityCheck,
            settings,
            venue);
    }

    // ---- session + drain ------------------------------------------

    /// Builds the session failover policy.
    ///
    /// @param store the session-binding store
    /// @param audit the audit mirror
    /// @return the session failover policy bean
    @Bean
    public SessionFailoverPolicy sessionFailoverPolicy(final SessionBindingStore store,
                                                          final AuditMirror audit) {
        return new SessionFailoverPolicy(store, audit);
    }

    /// Builds the host drainer.
    ///
    /// @param hostStore the host-state store
    /// @param agent the agent client
    /// @param audit the audit mirror
    /// @return the host drainer bean
    @Bean
    public HostDrainer hostDrainer(final HostStateStore hostStore, final AgentClient agent, final AuditMirror audit) {
        return new HostDrainer(hostStore, agent, audit);
    }

    // ---- market-data layer (T-0266) ---------------------------------

    /// The market-data layer's slot bindings.
    ///
    /// @param client the jetcd client
    /// @return the store
    @Bean
    public MarketDataSlotStore marketDataSlotStore(final Client client) {
        return new EtcdMarketDataSlotStore(client, ManifestHostResolver.MARKET_DATA_KEY_PREFIX);
    }

    /// Keeps the market-data layer's slots bound to live processes.
    ///
    /// @param store the slot bindings
    /// @param audit the audit mirror
    /// @param manifestStore the current manifest
    /// @param agent the agents, which report the processes (an agent that cannot be reached: its
    ///        host is lost)
    /// @return the binder
    @Bean
    public MarketDataSlotBinder marketDataSlotBinder(final MarketDataSlotStore store, final AuditMirror audit,
            final EtcdManifestStore manifestStore, final AgentClient agent) {
        return new MarketDataSlotBinder(store, audit,
            () -> manifestStore.read().map(EtcdManifestStore.ManifestWithRevision::manifest),
            (hostId, role) -> {
                try {
                    return agent.processStatus(hostId, role)
                        .map(s -> new MarketDataSlotBinder.ProcessState(s.running(), s.ready(), s.pid()));
                } catch (final RuntimeException e) {
                    return Optional.empty();
                }
            });
    }

    /// What changes when a manifest resizes the market-data layer.
    ///
    /// @param agent stops the dropped processes
    /// @return the layer
    @Bean
    public MarketDataLayer marketDataLayer(final AgentClient agent) {
        return new MarketDataLayer(agent, MarketDataParticipants::of);
    }

    // The tick's future is not kept: the bean's destroy method, shutdownNow, stops it, and the
    // tick catches its own failures.
    /// Runs the slot binder every second while this coordinator is the active one, or, if it does
    /// not contend for the coordinator lease, always (its writes are compare-and-sets, so two
    /// coordinators never both bind a slot).
    ///
    /// @param binder the binder
    /// @param lease the coordinator lease
    /// @return the ticker
    @Bean(destroyMethod = "shutdownNow")
    @SuppressWarnings("FutureReturnValueIgnored")
    public ScheduledExecutorService marketDataSlotTicker(final MarketDataSlotBinder binder,
            final CoordinatorLeaseManager lease) {
        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "market-data-slots");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleWithFixedDelay(() -> {
            if (lease.isContending() && !lease.isActive()) {
                return;
            }
            try {
                binder.tick();
            } catch (final RuntimeException e) {
                LOG.warn("Market-data slot binder: {}", e.toString());
            }
        }, 1, 1, TimeUnit.SECONDS);
        return ticker;
    }

    // ---- startup -------------------------------------------------

    /// Resume non-terminal deploys on coordinator startup (Rule CRD-4).
    ///
    /// @param event the application-ready event carrying the Spring context
    @EventListener(ApplicationReadyEvent.class)
    public void resumeInFlightDeploysOnStartup(final ApplicationReadyEvent event) {
        DeployDriver driver = event.getApplicationContext().getBean(DeployDriver.class);
        DeployStateStore store = event.getApplicationContext().getBean(DeployStateStore.class);
        List<String> candidateDeployIds = store.listDeployIds();
        if (candidateDeployIds.isEmpty()) {
            LOG.info("No in-flight deploys to resume");
            return;
        }
        List<DeployStatus> resumed = driver.resumeInFlightDeploys(candidateDeployIds);
        LOG.info("Resumed {} in-flight deploy(s) on startup", resumed.size());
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

    private static boolean anyMigrationOpen(final EtcdMigrationStore store) {
        // v1: conservative — flag the host as "has migration in progress"
        // if any open migration exists. MigrationRecord carries shard ids
        // not host ids, so we'd need a manifest lookup to do per-host
        // filtering; T-0092 / Phase 8 hardening tightens this.
        return store.readAll().stream()
            .map(MigrationRecord::phase)
            .anyMatch(p -> p != MigrationRecord.Phase.DONE && p != MigrationRecord.Phase.ABORTED);
    }
}

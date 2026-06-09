package com.soliscode.market.app.config;

import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.matching.InMemoryLeaseManager;
import com.soliscode.market.transport.chronicle.ChronicleQueueTransport;
import com.soliscode.market.transport.chronicle.ChronicleQueueTransportMatchingSide;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.text.TextCodec;
import com.soliscode.market.transport.inprocess.InProcessTransport;
import com.soliscode.market.transport.inprocess.InProcessTransportMatchingSide;

/// Role-gated source of the matching-engine transport beans for matching-only
/// JVMs (T-0091 Phase B-2 + B-3).
///
/// **Activation**: only when `market.topology=ROLE_DRIVEN` (orchestrator-driven
/// multi-process deploys) AND the role profile is active. Bean-definition
/// conflicts with `TopologyAConfiguration` / `TopologyBCConfiguration`
/// (`BeanDefinitionOverrideException` at registration time) prevented using
/// `@ConditionalOnMissingBean` alone — the topology-property guard ensures
/// mutual exclusion at definition registration, not just bean instantiation.
///
/// **Transport modes** (B-3, `market.transport.matching-channel.type`):
///
///   - `IN_PROCESS` (default): JCTools-backed queues. The matching JVM boots
///     but its transport queues are JVM-local; a separate session JVM cannot
///     reach this matching engine. Useful for boot-only smoke tests and the
///     `OrchestratorTopologyBMultiProcessIT` scaffolding before B-4 wires the
///     real inter-JVM transport.
///   - `CHRONICLE`: file-mediated IPC via [ChronicleQueueTransport] +
///     [ChronicleQueueTransportMatchingSide], rooted at
///     `market.transport.matching-channel.chronicle-path`. The session JVM's
///     [SessionTransportConfiguration] (B-3 follow-on) wires the matching-
///     facing side of the same queue pair. Both sides must point at the same
///     on-disk root.
@Configuration
@Profile({"matching-primary", "matching-standby"})
@ConditionalOnProperty(name = "market.topology", havingValue = "ROLE_DRIVEN")
public class MatchingTransportConfiguration {

    private static final Logger log = LoggerFactory.getLogger(MatchingTransportConfiguration.class);

    private final String channelType;
    private final String chroniclePath;
    private final String codecType;

    /// Creates the configuration, capturing the matching-channel transport
    /// and codec settings.
    ///
    /// @param channelTypeArg IN_PROCESS or CHRONICLE; default IN_PROCESS
    /// @param chroniclePathArg root dir for Chronicle Queue files in CHRONICLE mode
    /// @param codecTypeArg SBE or TEXT for the CHRONICLE codec; default SBE
    public MatchingTransportConfiguration(
            final @Value("${market.transport.matching-channel.type:IN_PROCESS}") String channelTypeArg,
            final @Value("${market.transport.matching-channel.chronicle-path:}") String chroniclePathArg,
            final @Value("${market.codec.type:SBE}") String codecTypeArg) {
        this.channelType = channelTypeArg;
        this.chroniclePath = chroniclePathArg;
        this.codecType = codecTypeArg;
    }

    /// Codec for `CHRONICLE` mode. Mirrors `TopologyBCConfiguration.codec`.
    /// Defined unconditionally so it's available whenever the role config
    /// activates; harmless in `IN_PROCESS` mode (the in-process transports
    /// don't encode).
    ///
    /// @return the matching command/event codec
    @Bean
    public Codec<MatchingCommand, MatchingEvent> codec() {
        if ("TEXT".equalsIgnoreCase(codecType)) {
            log.info("Matching transport codec: TEXT");
            return new TextCodec();
        }
        log.info("Matching transport codec: SBE");
        return new SbeCodec();
    }

    /// Session-facing transport view. In `CHRONICLE` mode this writes to the
    /// `commands/` queue under `chroniclePath`; in `IN_PROCESS` mode the
    /// queues are JVM-local. Marked `@Primary` so unqualified injectors
    /// resolve uniquely (mirrors `TopologyA/BCConfiguration`'s pattern).
    ///
    /// @param transport transport properties (queue capacity)
    /// @param codec     codec used in CHRONICLE mode
    /// @return the session-facing matching transport
    @Bean
    @Primary
    public Transport<MatchingCommand, MatchingEvent> matchingTransport(
            final TransportProperties transport, final Codec<MatchingCommand, MatchingEvent> codec) {
        if ("CHRONICLE".equalsIgnoreCase(channelType)) {
            Path root = requireChroniclePath();
            log.info("Matching transport: CHRONICLE rootDir={}", root);
            return new ChronicleQueueTransport<>(root, codec);
        }
        int capacity = transport.inboundQueueCapacity();
        log.info("Matching transport: IN_PROCESS capacity={}", capacity);
        return new InProcessTransport<>(capacity, InProcessTransport.QueueMode.MPSC);
    }

    /// Matching-engine view. In `CHRONICLE` mode this reads from the same
    /// `commands/` queue and writes to the `events/` queue — it does NOT wrap
    /// the session-facing transport bean above (the two are independent
    /// Chronicle Queue handles on the same on-disk paths). In `IN_PROCESS`
    /// mode it wraps the same `InProcessTransport` instance via
    /// [InProcessTransportMatchingSide].
    ///
    /// @param matchingTransport the session-facing transport (IN_PROCESS mode wraps it)
    /// @param codec             codec used in CHRONICLE mode
    /// @return the matching-engine transport view
    @Bean
    public Transport<MatchingCommand, MatchingEvent> matchingSideTransport(
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final Codec<MatchingCommand, MatchingEvent> codec) {
        if ("CHRONICLE".equalsIgnoreCase(channelType)) {
            Path root = requireChroniclePath();
            return new ChronicleQueueTransportMatchingSide<>(root, codec);
        }
        InProcessTransport<MatchingCommand, MatchingEvent> ipt =
                (InProcessTransport<MatchingCommand, MatchingEvent>) matchingTransport;
        return new InProcessTransportMatchingSide<>(ipt);
    }

    /// Matching-side lease manager. Real lease coordination across JVMs is
    /// the `EtcdLeaseManager` work (Topology C+).
    ///
    /// @return the in-memory matching lease manager
    @Bean
    public LeaseManager matchingLeaseManager() {
        return new InMemoryLeaseManager();
    }

    private Path requireChroniclePath() {
        if (chroniclePath == null || chroniclePath.isBlank()) {
            throw new IllegalStateException(
                "market.transport.matching-channel.type=CHRONICLE requires "
                + "market.transport.matching-channel.chronicle-path to be set");
        }
        return Path.of(chroniclePath);
    }
}

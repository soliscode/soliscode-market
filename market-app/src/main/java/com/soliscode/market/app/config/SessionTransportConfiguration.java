package com.soliscode.market.app.config;

import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.transport.chronicle.ChronicleQueueTransport;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.text.TextCodec;
import com.soliscode.market.transport.inprocess.InProcessTransport;

/// Role-gated source of the session-side matching-transport bean for
/// session-only JVMs (T-0091 Phase B-3, session-side counterpart of
/// [MatchingTransportConfiguration]).
///
/// **Activation**: only when `market.topology=ROLE_DRIVEN` AND the
/// `session-active` profile is active. Mirrors `MatchingTransportConfiguration`'s
/// activation guard so the two configs are mutually exclusive with the
/// topology-bundle configs (`TopologyAConfiguration` / `TopologyBCConfiguration`)
/// at bean-definition registration time.
///
/// **Transport modes** (`market.transport.matching-channel.type`):
///
///   - `IN_PROCESS` (default): in-JVM queues. A session-only JVM with this
///     setting boots but its outbound commands go to a queue nothing reads —
///     useful only as a boot-only smoke. (No matching engine in this JVM.)
///   - `CHRONICLE`: file-mediated IPC via [ChronicleQueueTransport]. The
///     matching JVM's [MatchingTransportConfiguration] in `CHRONICLE` mode
///     wires the matching-engine end of the same queue pair (commands/ +
///     events/) under the same `chronicle-path`.
///
/// **Codec**: `SBE` (default) or `TEXT` per `market.codec.type`. Must match
/// the matching JVM's codec — the wire formats are not interchangeable.
@Configuration
@Profile({"session-active", "admin-active"})
@ConditionalOnProperty(name = "market.topology", havingValue = "ROLE_DRIVEN")
public class SessionTransportConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SessionTransportConfiguration.class);

    private final String channelType;
    private final String chroniclePath;
    private final String codecType;

    /// Creates the configuration, capturing the matching-channel transport
    /// and codec settings.
    ///
    /// @param channelTypeArg   IN_PROCESS or CHRONICLE; default IN_PROCESS
    /// @param chroniclePathArg root dir for Chronicle Queue files in CHRONICLE mode
    /// @param codecTypeArg     SBE or TEXT for the CHRONICLE codec; default SBE
    public SessionTransportConfiguration(
            final @Value("${market.transport.matching-channel.type:IN_PROCESS}") String channelTypeArg,
            final @Value("${market.transport.matching-channel.chronicle-path:}") String chroniclePathArg,
            final @Value("${market.codec.type:SBE}") String codecTypeArg) {
        this.channelType = channelTypeArg;
        this.chroniclePath = chroniclePathArg;
        this.codecType = codecTypeArg;
    }

    /// Codec for `CHRONICLE` mode. Must match the matching JVM's codec.
    ///
    /// @return the matching command/event codec
    @Bean
    public Codec<MatchingCommand, MatchingEvent> codec() {
        if ("TEXT".equalsIgnoreCase(codecType)) {
            log.info("Session transport codec: TEXT");
            return new TextCodec();
        }
        log.info("Session transport codec: SBE");
        return new SbeCodec();
    }

    /// Session-facing matching transport. In `CHRONICLE` mode writes commands
    /// to `<chroniclePath>/commands/` and reads events from
    /// `<chroniclePath>/events/`; the matching JVM operates the inverse on
    /// the same files. Marked `@Primary` so unqualified injectors resolve
    /// uniquely if a second matching-transport bean is ever introduced.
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
            log.info("Session matching transport: CHRONICLE rootDir={}", root);
            return new ChronicleQueueTransport<>(root, codec);
        }
        int capacity = transport.inboundQueueCapacity();
        log.info("Session matching transport: IN_PROCESS capacity={} (queues are JVM-local)",
            capacity);
        return new InProcessTransport<>(capacity, InProcessTransport.QueueMode.MPSC);
    }

    /// `SessionTradingStateCache` fallback for `admin-active`-only JVMs where
    /// `SessionConfiguration` (the canonical producer in session-active) is
    /// not loaded. The `TradingScheduler` updates this cache as it fires
    /// per-instrument transitions; in an admin-only JVM the cache is local
    /// and unused (session-active maintains its own canonical cache
    /// via its own consumer of inbound state-change commands).
    ///
    /// @return the fallback session trading-state cache
    @Bean
    @ConditionalOnMissingBean(SessionTradingStateCache.class)
    public SessionTradingStateCache sessionTradingStateCache() {
        return new SessionTradingStateCache();
    }

    /// `OrderContextStore` fallback. `TradingScheduler` reserves this for a
    /// future GTD expiry scan / GTC re-validation path; in admin-only JVMs
    /// it's unused but the bean must exist to satisfy autowiring.
    ///
    /// @return the fallback order context store
    @Bean
    @ConditionalOnMissingBean(OrderContextStore.class)
    public OrderContextStore orderContextStore() {
        return new OrderContextStore();
    }

    /// `DailyVolumeStore` fallback. Same rationale as `OrderContextStore` —
    /// satisfies `TradingScheduler` autowiring in admin-only JVMs.
    ///
    /// @return the fallback daily-volume store
    @Bean
    @ConditionalOnMissingBean(DailyVolumeStore.class)
    public DailyVolumeStore dailyVolumeStore() {
        return new DailyVolumeStore();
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

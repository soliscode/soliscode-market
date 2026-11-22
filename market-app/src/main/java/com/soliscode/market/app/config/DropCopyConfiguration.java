/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.session.ArtioTradeCaptureReportBuilder;
import com.soliscode.market.session.DropCopyConsumerThread;
import com.soliscode.market.session.DropCopyDispatcher;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.TradePairingCoordinator;
import com.soliscode.market.session.TradeReportIdGenerator;

/// Wires the drop copy broadcast layer beans.
///
/// Active only when `market.drop-copy.enabled=true`.
///
/// T-0129 slice 4c2g — drop-copy delivery flipped from QFJ
/// `Session.sendToTarget` to Artio `Session.trySend`. The pairing
/// coordinator now hands off immutable [com.soliscode.market.session
/// .DropCopyTradeRecord] instances to the dispatcher; the consumer
/// thread builds an Artio `TradeCaptureReportEncoder` per record and
/// sends via the live Artio Session.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.drop-copy.enabled", havingValue = "true")
public class DropCopyConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(DropCopyConfiguration.class);

    /// Creates drop copy configuration.
    public DropCopyConfiguration() {}

    /// Creates the trade report ID generator.
    ///
    /// @return the trade report ID generator
    @Bean
    public TradeReportIdGenerator tradeReportIdGenerator() {
        return new TradeReportIdGenerator(1L);
    }

    /// Creates the Artio-side trade capture report builder used by the
    /// drop copy consumer thread.
    ///
    /// @param tradeReportIdGenerator generator for unique trade report IDs
    /// @param instrumentService      Feature 041: the instruments' reference data
    /// @param tradingSessions        T-0291: the instruments' trading dates, for `TradeDate (75)`
    /// @param orderBookTrdSubType    T-0307: TrdSubType (829) of an order-book trade's report
    ///                               (`market.drop-copy.trd-sub-type.order-book`, default 1; -1 leaves it off)
    /// @param rfqTrdSubType          T-0307: the same for an RFQ trade (`market.drop-copy.trd-sub-type.rfq`,
    ///                               default 2)
    /// @return the trade capture report builder
    @Bean
    public ArtioTradeCaptureReportBuilder artioTradeCaptureReportBuilder(
            final TradeReportIdGenerator tradeReportIdGenerator, final InstrumentService instrumentService,
            final ObjectProvider<TradingSessions> tradingSessions,
            final @Value("${market.drop-copy.trd-sub-type.order-book:1}") int orderBookTrdSubType,
            final @Value("${market.drop-copy.trd-sub-type.rfq:2}") int rfqTrdSubType) {
        if (orderBookTrdSubType < -1 || rfqTrdSubType < -1) {
            throw new IllegalStateException("market.drop-copy.trd-sub-type.order-book and .rfq must be -1 (left off)"
                    + " or a TrdSubType of 0 or more: " + orderBookTrdSubType + ", " + rfqTrdSubType);
        }
        ArtioTradeCaptureReportBuilder builder = new ArtioTradeCaptureReportBuilder(tradeReportIdGenerator,
                instrumentService);
        builder.setTradingDates(tradingSessions.getIfAvailable());
        builder.setTrdSubTypes(orderBookTrdSubType, rfqTrdSubType);
        return builder;
    }

    /// Creates the drop copy event dispatcher.
    ///
    /// @param dropCopy drop-copy configuration (queue sizing)
    /// @param membership the membership, whose runtime session changes are held and let go (T-0307)
    /// @return the drop copy dispatcher
    @Bean
    public DropCopyDispatcher dropCopyDispatcher(final DropCopyProperties dropCopy,
            final ObjectProvider<MembershipService> membership) {
        int queueCapacity = dropCopy.queueSize() > 0
                ? dropCopy.queueSize()
                : 4096;
        DropCopyDispatcher dispatcher = new DropCopyDispatcher(queueCapacity);
        // T-0307: reports made before the configured sessions are held (a poller's start-up catch-up)
        // wait for them ([#dropCopyHeldSessions]).
        dispatcher.awaitConfiguredSessions();
        // A drop-copy session added at runtime is held from then on; one removed lets go of its queue.
        MembershipService members = membership.getIfAvailable();
        if (members != null) {
            members.onSessionAdded((session, by) -> {
                if (session.sessionType() == SessionType.DROP_COPY) {
                    dispatcher.hold(DropCopyDispatcher.compositeKey(session.senderCompId(), session.targetCompId()),
                            session.firmId());
                }
            });
            members.onSessionUpdated((previous, current, by) -> {
                // A firm changed: held again under the new firm (a queue under the old one is let go).
                if (current.sessionType() == SessionType.DROP_COPY && !current.removed()) {
                    dispatcher.hold(DropCopyDispatcher.compositeKey(current.senderCompId(), current.targetCompId()),
                            current.firmId());
                }
            });
            members.onSessionRemoved((session, by, reason) -> {
                if (session.sessionType() == SessionType.DROP_COPY) {
                    dispatcher.unhold(DropCopyDispatcher.compositeKey(session.senderCompId(), session.targetCompId()));
                }
            });
        }
        return dispatcher;
    }

    /// T-0307 (Feature 017 Rule DC-7): once every bean is made (the session registry filled from the
    /// settings or the database), every configured drop-copy session is held, so reports queue for it
    /// until its logon, whether or not it has logged on yet. Logons are taken only after start-up; a
    /// report made before (a poller's start-up catch-up) waits in the dispatcher and is handed over.
    ///
    /// @param dispatcher the drop-copy dispatcher
    /// @param sessionRegistry the configured sessions
    /// @return the hook
    @Bean
    public SmartInitializingSingleton dropCopyHeldSessions(final DropCopyDispatcher dispatcher,
            final SessionRegistry sessionRegistry) {
        return () -> {
            Map<String, Integer> configured = new LinkedHashMap<>();
            for (final SessionRegistry.SessionInfo info : sessionRegistry.sessions()) {
                if (info.sessionType() == SessionRegistry.SessionType.DROP_COPY) {
                    configured.put(DropCopyDispatcher.compositeKey(info.senderCompId(), info.targetCompId()),
                            info.firmId());
                }
            }
            dispatcher.holdConfigured(configured);
            LOG.info("Drop copy: {} configured session(s) held from start-up", configured.size());
        };
    }

    /// Creates the trade pairing coordinator for drop copy delivery.
    ///
    /// @param orderContextStore  store resolving order context for paired trades
    /// @param dropCopyDispatcher dispatcher the coordinator publishes to
    /// @return the trade pairing coordinator
    @Bean
    public TradePairingCoordinator tradePairingCoordinator(
            final OrderContextStore orderContextStore,
            final DropCopyDispatcher dropCopyDispatcher) {
        return new TradePairingCoordinator(orderContextStore, dropCopyDispatcher);
    }

    /// Single daemon thread that drains all drop-copy session MPSC queues and
    /// delivers TradeCaptureReports via Artio `Session.trySend`.
    ///
    /// @param dispatcher the dispatcher whose queues are drained
    /// @param builder    builder that formats trade capture reports
    /// @return the drop copy consumer thread
    @Bean(initMethod = "start", destroyMethod = "stop")
    public DropCopyConsumerThread dropCopyConsumerThread(
            final DropCopyDispatcher dispatcher,
            final ArtioTradeCaptureReportBuilder builder) {
        return new DropCopyConsumerThread(dispatcher, builder);
    }
}

/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.TradingDates;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.ArtioTradeCaptureReportBuilder;
import com.soliscode.market.session.DropCopyPairer;
import com.soliscode.market.session.DropCopyService;

/// Drop copy in a gateway, off a matching cluster (T-0606, ADR 064 section 5): the gateway's outbound poller feeds
/// every fill to [DropCopyService]'s pairer, and RFQ's trades go in as they come; the reports are kept for the
/// window, in memory, and sent to each drop-copy session that logs on. On a matching cluster drop copy is the
/// drop-copy role's ([DropCopyRoleConfiguration]), and a gateway with drop copy on is refused at start.
///
/// Active only when `market.drop-copy.enabled=true`.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.drop-copy.enabled", havingValue = "true")
public class DropCopyConfiguration {

    /// Creates drop copy configuration.
    public DropCopyConfiguration() {}

    /// The builder of each TradeCaptureReport.
    ///
    /// @param instrumentService Feature 041: the instruments' reference data
    /// @param tradingSessions T-0291: the instruments' trading dates, for `TradeDate (75)`
    /// @param orderBookTrdSubType T-0307: TrdSubType (829) of an order-book trade's report
    ///        (`market.drop-copy.trd-sub-type.order-book`, default 1; -1 leaves it off)
    /// @param rfqTrdSubType T-0307: the same for an RFQ trade (`market.drop-copy.trd-sub-type.rfq`, default 2)
    /// @return the builder
    @Bean
    public ArtioTradeCaptureReportBuilder artioTradeCaptureReportBuilder(final InstrumentService instrumentService,
            final ObjectProvider<TradingSessions> tradingSessions,
            final @Value("${market.drop-copy.trd-sub-type.order-book:1}") int orderBookTrdSubType,
            final @Value("${market.drop-copy.trd-sub-type.rfq:2}") int rfqTrdSubType) {
        return builder(instrumentService, tradingSessions.getIfAvailable(), orderBookTrdSubType, rfqTrdSubType);
    }

    /// Drop copy's reports and sessions; its sender thread starts with the context.
    ///
    /// @param dropCopy `market.drop-copy.*`
    /// @param builder the report builder
    /// @param membership account names
    /// @param instruments symbols and the instruments
    /// @param clock the venue clock
    /// @param tradingSessions the trading dates
    /// @return the service
    @Bean(initMethod = "start", destroyMethod = "stop")
    public DropCopyService dropCopyService(final DropCopyProperties dropCopy,
            final ArtioTradeCaptureReportBuilder builder, final ObjectProvider<MembershipService> membership,
            final InstrumentService instruments, final VenueClock clock,
            final ObjectProvider<TradingSessions> tradingSessions) {
        return service(dropCopy, builder, membership.getIfAvailable(), instruments, clock,
                tradingSessions.getIfAvailable(), null);
    }

    /// The builder, checked (shared with the drop-copy role).
    ///
    /// @param instruments the instruments' reference data
    /// @param dates the trading dates, or `null`
    /// @param orderBookTrdSubType the order book's TrdSubType, -1 for none
    /// @param rfqTrdSubType RFQ's TrdSubType, -1 for none
    /// @return the builder
    static ArtioTradeCaptureReportBuilder builder(final InstrumentService instruments,
            final @Nullable TradingDates dates, final int orderBookTrdSubType,
            final int rfqTrdSubType) {
        if (orderBookTrdSubType < -1 || rfqTrdSubType < -1) {
            throw new IllegalStateException("market.drop-copy.trd-sub-type.order-book and .rfq must be -1 (left off)"
                    + " or a TrdSubType of 0 or more: " + orderBookTrdSubType + ", " + rfqTrdSubType);
        }
        ArtioTradeCaptureReportBuilder builder = new ArtioTradeCaptureReportBuilder(instruments);
        builder.setTradingDates(dates);
        builder.setTrdSubTypes(orderBookTrdSubType, rfqTrdSubType);
        return builder;
    }

    /// The service (shared with the drop-copy role).
    ///
    /// @param dropCopy the settings
    /// @param builder the builder
    /// @param members account names, or `null`
    /// @param instruments the instruments
    /// @param clock the venue clock
    /// @param dates the trading dates, or `null`
    /// @param firms the role's partition's firms, or `null` for every trade (a gateway off a cluster)
    /// @return the service, not started
    static DropCopyService service(final DropCopyProperties dropCopy, final ArtioTradeCaptureReportBuilder builder,
            final @Nullable MembershipService members, final InstrumentService instruments,
            final VenueClock clock, final @Nullable TradingDates dates, final @Nullable Set<Integer> firms) {
        return new DropCopyService(dropCopy.serviceSettings(), builder,
                sink -> new DropCopyPairer(members, instruments, clock, dates, sink), clock, dates, instruments,
                DropCopyService::realEpochNanos, firms);
    }
}

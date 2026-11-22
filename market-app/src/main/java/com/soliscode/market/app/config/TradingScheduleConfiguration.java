/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;

/// Wires the `TradingScheduler` bean.
///
/// As of Feature 035 the scheduler is fully time-driven: per-instrument
/// schedule resolved from `market.instruments[*].schedule` (with
/// `Schedule.equityDefaults()` fallback), bound to the venue zone
/// derived from `market.trading-schedule.timezone`, and fed by either
/// the system `Clock` (production) or an injected `Clock` (tests).
@Configuration
@Profile("admin-active")
public class TradingScheduleConfiguration {

    /// Creates trading schedule configuration.
    public TradingScheduleConfiguration() {}

    /// Creates the trading scheduler.
    ///
    /// @param matchingTransport matching transport
    /// @param sessionTradingStateCache session trading state cache
    /// @param orderContextStore order context store
    /// @param dailyVolumeStore daily volume store
    /// @param instrumentsProps instrument catalog properties
    /// @param tradingSchedule trading schedule properties
    /// @param venueClock the venue clock (T-0218)
    /// @param adminBroadcastChannel optional admin broadcast channel for
    ///        market-state commands; null in Topology A (publishes no-op)
    /// @param publishMarketOpenOnStart true to bootstrap `MARKET_STATE_OPEN`
    ///        at start (test overlays); default false
    /// @param reconcileOnStart whether the scheduler, when it starts, brings each instrument to the
    ///        state its schedule gives for that moment (T-0242); default true
    /// @param marketStateManager this JVM's market state, when it hosts the session layer
    /// @param tradingCalendar the trading calendar (ADR-040)
    /// @param topology `market.topology`; outside `ROLE_DRIVEN` the scheduler applies market open /
    ///        close to the local market state itself (T-0195)
    /// @return trading scheduler
    /// @throws IllegalStateException if a schedule mode (T-0256) is neither `DAILY` nor `CONTINUOUS`
    @Bean(initMethod = "start", destroyMethod = "stop")
    public TradingScheduler tradingScheduler(
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final SessionTradingStateCache sessionTradingStateCache,
            final OrderContextStore orderContextStore,
            final DailyVolumeStore dailyVolumeStore,
            final InstrumentsProperties instrumentsProps,
            final TradingScheduleProperties tradingSchedule,
            final VenueClock venueClock,
            // T-0091 Phase C-3: optional admin broadcast for market-state
            // commands. Absent in Topology A and any deploy where the
            // admin broadcast channel isn't wired; market-state publishes
            // become no-ops in that case.
            final @Autowired(required = false) @Nullable AdminBroadcastChannel adminBroadcastChannel,
            // T-0091 Phase C-7: bootstrap MARKET_STATE_OPEN at start().
            // Set true by the multi-process integration test overlay so
            // the session JVM accepts FIX logons without waiting for the
            // venue's scheduled opening time. Default false — production
            // relies on schedule-driven firing.
            final @Value("${market.trading-scheduler.publish-market-open-on-start:false}")
            boolean publishMarketOpenOnStart,
            final @Value("${market.trading-scheduler.reconcile-on-start:true}") boolean reconcileOnStart,
            final ObjectProvider<MarketStateManager> marketStateManager,
            final TradingCalendar tradingCalendar,
            final @Value("${market.topology:}") String topology) {
        ZoneId zoneId = tradingSchedule.zoneId();
        TradingScheduler scheduler = new TradingScheduler(
                matchingTransport, sessionTradingStateCache, instrumentIds(instrumentsProps),
                orderContextStore, dailyVolumeStore,
                schedules(instrumentsProps, tradingSchedule), zoneId, venueClock,
                adminBroadcastChannel);
        scheduler.setTradingCalendar(tradingCalendar);
        scheduler.setPublishMarketOpenOnStart(publishMarketOpenOnStart);
        scheduler.setReconcileOnStart(reconcileOnStart);
        scheduler.setContinuousInstruments(ScheduleMode.continuousInstruments(tradingSchedule, instrumentsProps));
        // T-0195: outside role-driven deployments no broadcast consumer applies MARKET_STATE_* to this
        // JVM's session layer, so the scheduler applies it directly.
        if (!"ROLE_DRIVEN".equals(topology)) {
            scheduler.setLocalMarketState(marketStateManager.getIfAvailable());
        }
        return scheduler;
    }

    /// The configured instruments' ids, in order.
    ///
    /// @param instrumentsProps the instrument settings
    /// @return the ids, empty when there are none
    static List<Integer> instrumentIds(final InstrumentsProperties instrumentsProps) {
        return instrumentsProps.instruments() != null
                ? instrumentsProps.instruments().stream()
                        .map(InstrumentsProperties.InstrumentConfig::id)
                        .collect(Collectors.toList())
                : List.of();
    }

    /// Each configured instrument's schedule: its own, else the venue's.
    ///
    /// @param instrumentsProps the instrument settings
    /// @param tradingSchedule the venue's schedule settings
    /// @return the schedules by instrument id, in order
    static Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedules(
            final InstrumentsProperties instrumentsProps, final TradingScheduleProperties tradingSchedule) {
        Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedules = new LinkedHashMap<>();
        if (instrumentsProps.instruments() != null) {
            for (final InstrumentsProperties.InstrumentConfig cfg : instrumentsProps.instruments()) {
                schedules.put(cfg.id(), cfg.scheduleWith(tradingSchedule));
            }
        }
        return schedules;
    }
}

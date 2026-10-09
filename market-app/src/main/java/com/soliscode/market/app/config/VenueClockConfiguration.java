package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.ScaledVenueClock;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;

/// T-0218 — the venue clock bean: the system clock unless `market.clock.*` asks for a custom one.
/// Everything in the venue that acts by the time of day reads this bean.
@Configuration
public class VenueClockConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(VenueClockConfiguration.class);

    /// Creates the configuration.
    public VenueClockConfiguration() {
    }

    /// The venue clock.
    ///
    /// @param properties `market.clock.*`
    /// @return the system clock, or the configured custom clock
    @Bean
    @ConditionalOnMissingBean(VenueClock.class)
    public VenueClock venueClock(final ClockProperties properties) {
        return create(properties, Instant.ofEpochMilli(RealTime.millis()));
    }

    /// A `java.time.Clock` view of the venue clock in the trading schedule's time zone, for
    /// components written against that type.
    ///
    /// @param venueClock the venue clock
    /// @param tradingSchedule supplies the venue time zone
    /// @return the view
    @Bean
    @ConditionalOnMissingBean(Clock.class)
    public Clock venueJavaClock(final VenueClock venueClock, final TradingScheduleProperties tradingSchedule) {
        String zone = tradingSchedule.timezone();
        return venueClock.asClock(ZoneId.of(zone != null ? zone : "UTC"));
    }

    /// Gives the venue clock to every [VenueClockAware] bean before it is initialised, so no
    /// component that reads the time of day can be left on the system clock by a missed setter.
    ///
    /// @param venueClock the venue clock, resolved when the first such bean is created
    /// @return the post-processor
    @Bean
    public static BeanPostProcessor venueClockAwarePostProcessor(final ObjectProvider<VenueClock> venueClock) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
                if (bean instanceof VenueClockAware aware) {
                    aware.setVenueClock(venueClock.getObject());
                }
                return bean;
            }
        };
    }

    /// Builds the clock `properties` describe.
    ///
    /// @param properties `market.clock.*`
    /// @param now the current real time, used as the anchor when none is configured
    /// @return the system clock, or the custom clock
    static VenueClock create(final ClockProperties properties, final Instant now) {
        if (!properties.custom()) {
            return VenueClock.SYSTEM;
        }
        if (properties.start() != null && properties.offset() != null) {
            throw new IllegalStateException(
                    "market.clock.start and market.clock.offset are alternatives; set one of them");
        }
        Instant anchor = properties.anchor() != null ? properties.anchor() : now;
        Instant start = properties.start() != null ? properties.start()
                : properties.offset() != null ? anchor.plus(properties.offset()) : anchor;
        double rate = properties.rate() != null ? properties.rate() : 1.0d;
        ScaledVenueClock clock = new ScaledVenueClock(start, anchor, rate);
        LOG.warn("Venue runs on a CUSTOM CLOCK: start={} anchor={} rate={} (anchor {}); venue time is now {}",
                start, anchor, rate, properties.anchor() != null ? "configured" : "defaulted to process start",
                clock.instant());
        return clock;
    }
}

/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;

import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;

/// T-0225 — the process's [AeronClientTerminationGuard]. Imported by every configuration that
/// creates an Aeron client, so it is present in whichever application context those are used.
///
/// The two settings are read with `@Value` so that they are available in a relay-only context,
/// where `ArtioProperties` may not be bound.
@Configuration
public class AeronClientGuardConfiguration {

    private volatile @Nullable AeronClientTerminationGuard guard;

    /// Creates the configuration class.
    public AeronClientGuardConfiguration() { }

    /// The guard.
    ///
    /// @param driverTimeoutSeconds   driver timeout of the venue's Aeron clients; default 60 s,
    ///                               the same as the media driver's client-liveness timeout
    /// @param shutdownTimeoutSeconds how long the orderly shutdown after a client termination
    ///                               may take before the JVM is halted; default 20 s
    /// @return the guard
    @Bean
    public AeronClientTerminationGuard aeronClientTerminationGuard(
            @Value("${market.artio.driver-timeout-seconds:60}") final long driverTimeoutSeconds,
            @Value("${market.artio.termination-shutdown-timeout-seconds:20}") final long shutdownTimeoutSeconds) {
        final AeronClientTerminationGuard created = new AeronClientTerminationGuard(
                TimeUnit.SECONDS.toMillis(driverTimeoutSeconds), TimeUnit.SECONDS.toMillis(shutdownTimeoutSeconds));
        this.guard = created;
        return created;
    }

    /// Takes over the closing of every Artio engine and library bean, so that it goes through
    /// [AeronClientTerminationGuard#closeUnlessTerminating]. Those beans are declared with
    /// `destroyMethod = ""`; this registers their destruction under the bean's own name, which
    /// keeps Spring's ordering (a bean's dependents are destroyed before it).
    ///
    /// @param beanFactory the context's bean factory
    /// @return the post-processor
    @Bean
    public static BeanPostProcessor artioGuardedCloseRegistrar(final ConfigurableListableBeanFactory beanFactory) {
        if (!(beanFactory instanceof DefaultSingletonBeanRegistry registry)) {
            throw new IllegalStateException("Cannot register guarded closing of Artio beans with "
                    + beanFactory.getClass().getName());
        }
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(final Object bean, final String beanName) {
                if (bean instanceof FixEngine || bean instanceof FixLibrary) {
                    final AutoCloseable component = (AutoCloseable) bean;
                    registry.registerDisposableBean(beanName, () -> beanFactory
                            .getBean(AeronClientTerminationGuard.class)
                            .closeUnlessTerminating(beanName, component));
                }
                return bean;
            }
        };
    }

    /// A closing context closes its Aeron clients itself: tell the guard before any bean is
    /// destroyed.
    ///
    /// @param event the context-closed event
    @EventListener
    public void onContextClosed(final ContextClosedEvent event) {
        final AeronClientTerminationGuard current = guard;
        if (current != null) {
            current.shuttingDown();
        }
    }
}

/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.config.MdArtioSessions;
import com.soliscode.market.session.ArtioMarketAcceptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// The waits for the venue to take a client's session, on mocks of the venue's beans.
@Tag("unit")
class ArtioVenueSessionsTest {

    private static final Duration SHORT = Duration.ofMillis(60);

    @Test
    void awaitAcquiredReturnsOnceTheAcceptorHasTheSession() {
        ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
        when(acceptor.isSessionRegistered("VENUE", "CLIENT")).thenReturn(false, false, true);

        ArtioVenueSessions.awaitAcquired(venueWith(ArtioMarketAcceptor.class, acceptor), "VENUE", "CLIENT",
                Duration.ofSeconds(5));

        verify(acceptor, times(3)).isSessionRegistered("VENUE", "CLIENT");
    }

    @Test
    void awaitAcquiredFailsWithoutTheSessionOrWithoutAnAcceptor() {
        ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);

        assertThatThrownBy(() -> ArtioVenueSessions.awaitAcquired(venueWith(ArtioMarketAcceptor.class, acceptor),
                "VENUE", "CLIENT", SHORT))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("VENUE->CLIENT");
        assertThatThrownBy(() -> ArtioVenueSessions.awaitAcquired(venueWith(ArtioMarketAcceptor.class, null),
                "VENUE", "CLIENT", SHORT))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("No ArtioMarketAcceptor");
    }

    @Test
    void awaitMdAcquiredReturnsOnceTheLibraryHasTheSession() {
        MdArtioSessions sessions = mock(MdArtioSessions.class);
        when(sessions.isAcquired("VENUE", "MD")).thenReturn(false, true);

        ArtioVenueSessions.awaitMdAcquired(venueWith(MdArtioSessions.class, sessions), "VENUE", "MD",
                Duration.ofSeconds(5));

        verify(sessions, times(2)).isAcquired("VENUE", "MD");
    }

    @Test
    void awaitMdAcquiredFailsWithoutTheSessionOrWithoutTheLibrary() {
        assertThatThrownBy(() -> ArtioVenueSessions.awaitMdAcquired(
                venueWith(MdArtioSessions.class, mock(MdArtioSessions.class)), "VENUE", "MD", SHORT))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market-data session VENUE->MD");
        assertThatThrownBy(() -> ArtioVenueSessions.awaitMdAcquired(venueWith(MdArtioSessions.class, null),
                "VENUE", "MD", SHORT))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("No MD Artio library");
    }

    @Test
    void disconnectMdAsksTheLibraryToDropTheSession() {
        MdArtioSessions sessions = mock(MdArtioSessions.class);
        when(sessions.disconnectSession("VENUE", "MD", "test")).thenReturn(true);

        assertThat(ArtioVenueSessions.disconnectMd(venueWith(MdArtioSessions.class, sessions), "VENUE", "MD",
                "test")).isTrue();
        assertThatThrownBy(() -> ArtioVenueSessions.disconnectMd(venueWith(MdArtioSessions.class, null), "VENUE",
                "MD", "test")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void awaitRegisteredWaitsWithoutFailingAndSkipsAVenueWithoutAnAcceptor() {
        ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
        when(acceptor.isSessionRegistered("CLIENT", "VENUE")).thenReturn(false, true);

        ArtioVenueSessions.awaitRegistered(acceptor, "CLIENT", "VENUE", Duration.ofSeconds(5));
        verify(acceptor, times(2)).isSessionRegistered("CLIENT", "VENUE");

        ArtioMarketAcceptor never = mock(ArtioMarketAcceptor.class);
        ArtioVenueSessions.awaitRegistered(never, "CLIENT", "VENUE", SHORT);
        ArtioVenueSessions.awaitRegistered(null, "CLIENT", "VENUE", SHORT);
    }

    @Test
    void awaitUntilStopsWhenTheConditionHoldsTheTimeoutPassesOrTheThreadIsInterrupted() {
        AtomicInteger checks = new AtomicInteger();
        assertThat(Poller.awaitUntil(() -> checks.incrementAndGet() == 3, Duration.ofSeconds(5),
                Duration.ofMillis(1))).isTrue();
        assertThat(checks).hasValue(3);

        assertThat(Poller.awaitUntil(() -> false, SHORT, Duration.ofMillis(5))).isFalse();

        Thread.currentThread().interrupt();
        try {
            assertThat(Poller.awaitUntil(() -> false, Duration.ofSeconds(30), Duration.ofMillis(5))).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> ConfigurableApplicationContext venueWith(final Class<T> type,
            final @Nullable T bean) {
        ConfigurableApplicationContext venue = mock(ConfigurableApplicationContext.class);
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        when(venue.getBeanProvider(type)).thenReturn(provider);
        return venue;
    }
}

/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;

import com.soliscode.market.session.OfflineSessions;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.VersionedSessionIdStrategy;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.fixt.builder.LogonEncoder;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.session.SessionCustomisationStrategy;
import uk.co.real_logic.artio.session.SessionIdStrategy;
import uk.co.real_logic.artio.validation.PersistenceLevel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// The order-entry engine's set-up ([SessionArtioLibraryConfiguration]): its limits and stores,
/// the library's request for a session the engine announces (T-0325), and the deferred bind of the
/// acceptor (T-0155), which waits for the library and retries a refused bind until its deadline.
@Tag("unit")
class SessionArtioLibraryConfigurationTest {

    @TempDir
    Path dir;

    private final FixEngine engine = mock(FixEngine.class);
    private final FixLibrary library = mock(FixLibrary.class);

    @Test
    @DisplayName("the slow-consumer limits and the message buffers are set only where configured")
    void theLimitsAreSetWhereConfigured() {
        EngineConfiguration defaults = new EngineConfiguration();
        EngineConfiguration untouched = new EngineConfiguration();
        SessionArtioLibraryConfiguration.applyLimits(untouched, null, null);
        assertThat(untouched.senderMaxBytesInBuffer()).isEqualTo(defaults.senderMaxBytesInBuffer());
        assertThat(untouched.receiverBufferSize()).isEqualTo(defaults.receiverBufferSize());

        EngineConfiguration cfg = new EngineConfiguration();
        SessionArtioLibraryConfiguration.applyLimits(cfg,
                new SessionArtioLibraryConfiguration.SlowConsumerLimit(1 << 20, Duration.ofSeconds(3)),
                new SessionArtioLibraryConfiguration.MessageBuffers(64 * 1024, 32 * 1024));
        assertThat(cfg.senderMaxBytesInBuffer()).isEqualTo(1 << 20);
        assertThat(cfg.slowConsumerTimeoutInMs()).isEqualTo(3_000L);
        assertThat(cfg.receiverBufferSize()).isEqualTo(64 * 1024);
        assertThat(cfg.sessionBufferSize()).isEqualTo(32 * 1024);
    }

    @Test
    @DisplayName("with a session store the messages are logged and a Logon's numbers kept unless it starts afresh")
    void withASessionStoreTheMessagesAreLogged() {
        OrderEntryAuthenticationStrategy auth = mock(OrderEntryAuthenticationStrategy.class);
        AbstractLogonDecoder fresh = mock(AbstractLogonDecoder.class);
        AbstractLogonDecoder continuing = mock(AbstractLogonDecoder.class);
        when(auth.startsAfresh(fresh)).thenReturn(true);
        EngineConfiguration cfg = new EngineConfiguration();

        OrderEntrySessionStore store = mock(OrderEntrySessionStore.class);
        SessionArtioLibraryConfiguration.applyStores(cfg, auth, store);

        assertThat(cfg.logInboundMessages()).isTrue();
        assertThat(cfg.logOutboundMessages()).isTrue();
        assertThat(cfg.sessionPersistenceStrategy().getPersistenceLevel(fresh))
                .isEqualTo(PersistenceLevel.TRANSIENT_SEQUENCE_NUMBERS);
        assertThat(cfg.sessionPersistenceStrategy().getPersistenceLevel(continuing))
                .isEqualTo(PersistenceLevel.PERSISTENT_SEQUENCE_NUMBERS);
        verify(store).configure(cfg);
    }

    @Test
    @DisplayName("T-0182: by version the engine and library key sessions by version, and FIXT.1.1 is added")
    void byVersionSessionsAreKeyedByVersion() {
        OeSessionSetup setup = OeSessionSetup.byVersion("FIX.4.4");
        EngineConfiguration engineCfg = new EngineConfiguration();
        LibraryConfiguration libraryCfg = new LibraryConfiguration();
        SessionArtioLibraryConfiguration.applySetup(engineCfg, setup);
        SessionArtioLibraryConfiguration.applySessions(libraryCfg, setup);

        assertThat(engineCfg.sessionIdStrategy()).isInstanceOf(VersionedSessionIdStrategy.class);
        assertThat(libraryCfg.sessionIdStrategy()).isInstanceOf(VersionedSessionIdStrategy.class);
        assertThat(engineCfg.acceptorFixDictionaryOverrides()).containsOnlyKeys("FIXT.1.1");
        for (final SessionCustomisationStrategy logons : List.of(engineCfg.sessionCustomisationStrategy(),
                libraryCfg.sessionCustomisationStrategy())) {
            LogonEncoder fixt = new LogonEncoder();
            logons.configureLogon(fixt, 1L);
            assertThat(fixt.defaultApplVerIDAsString()).isEqualTo("9");
        }
    }

    @Test
    @DisplayName("T-0182: with one version the engine and library have Artio's own key, and drop copy has no setup")
    void withOneVersionSessionsHaveArtiosKey() {
        OeSessionSetup setup = OeSessionSetup.oneVersion("FIX.4.4");
        Class<?> artios = SessionIdStrategy.senderAndTarget().getClass();
        EngineConfiguration engineCfg = new EngineConfiguration();
        LibraryConfiguration libraryCfg = new LibraryConfiguration();
        SessionArtioLibraryConfiguration.applySetup(engineCfg, setup);
        SessionArtioLibraryConfiguration.applySessions(libraryCfg, setup);
        assertThat(engineCfg.sessionIdStrategy()).hasSameClassAs(libraryCfg.sessionIdStrategy()).isInstanceOf(artios)
                .isNotSameAs(libraryCfg.sessionIdStrategy());
        assertThat(engineCfg.acceptorFixDictionaryOverrides()).isEmpty();

        EngineConfiguration dropCopy = new EngineConfiguration();
        SessionCustomisationStrategy before = dropCopy.sessionCustomisationStrategy();
        SessionArtioLibraryConfiguration.applySetup(dropCopy, null);
        assertThat(dropCopy.sessionIdStrategy()).isInstanceOf(artios);
        assertThat(dropCopy.acceptorFixDictionaryOverrides()).isEmpty();
        assertThat(dropCopy.sessionCustomisationStrategy()).isSameAs(before);
    }

    @Test
    @DisplayName("ADR 056: the configured session path is the store's, except on a matching cluster, where none is")
    void theSessionPathIsNotUsedOnAMatchingCluster() {
        assertThat(SessionArtioLibraryConfiguration.storePath(dir, true)).as("configured, on a cluster").isNull();
        assertThat(SessionArtioLibraryConfiguration.storePath(dir, false)).as("configured, no cluster")
                .isSameAs(dir);
        assertThat(SessionArtioLibraryConfiguration.storePath(null, true)).as("not configured, on a cluster")
                .isNull();
        assertThat(SessionArtioLibraryConfiguration.storePath(null, false)).as("not configured, no cluster")
                .isNull();
    }

    @Test
    @DisplayName("without a store the engine logs nothing")
    void withoutAStoreTheEngineLogsNothing() {
        EngineConfiguration cfg = new EngineConfiguration().logInboundMessages(false).logOutboundMessages(false);
        SessionArtioLibraryConfiguration.applyStores(cfg, mock(OrderEntryAuthenticationStrategy.class), null);
        assertThat(cfg.logInboundMessages()).isFalse();
        assertThat(cfg.logOutboundMessages()).isFalse();
    }

    @Test
    @DisplayName("an announced session is asked for from its Logon when the engine logs inbound messages")
    void anAnnouncedSessionIsAskedForFromItsLogon() {
        SessionArtioLibraryConfiguration.requestSession(null, 5L, true, 3, 1);
        SessionArtioLibraryConfiguration.requestSession(library, 5L, true, 3, 1);
        verify(library).requestSession(5L, 3, 1, 5_000L);
        SessionArtioLibraryConfiguration.requestSession(library, 6L, false, 3, 1);
        verify(library).requestSession(6L, FixLibrary.NO_MESSAGE_REPLAY, FixLibrary.NO_MESSAGE_REPLAY, 5_000L);
        verify(library, times(2)).requestSession(anyLong(), anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("T-0513: an active process waits for its library, holds the known sessions, then reads its "
            + "state back, all before its acceptor is bound; a cold spare does none of it at start")
    @SuppressWarnings("unchecked")
    void theBinderReadsTheStateBackBeforeTheBind() {
        OfflineSessions offline = mock(OfflineSessions.class);
        GatewayReadBack gatewayReadBack = mock(GatewayReadBack.class);
        ObjectProvider<GatewayReadBack> readBack = mock(ObjectProvider.class);
        doAnswer(call -> {
            ((Consumer<GatewayReadBack>) call.getArgument(0)).accept(gatewayReadBack);
            return null;
        }).when(readBack).ifAvailable(any());
        MdArtioLibraryConfiguration.LibraryPoller poller = mock(MdArtioLibraryConfiguration.LibraryPoller.class);
        when(library.isConnected()).thenReturn(false, true);
        SessionArtioLibraryConfiguration configuration = new SessionArtioLibraryConfiguration();

        configuration.artioOeEngineBinder(engine, library, poller, "ACTIVE", offline, readBack);

        InOrder order = inOrder(library, offline, gatewayReadBack);
        order.verify(library, times(2)).isConnected();
        order.verify(offline).holdKnown();
        order.verify(gatewayReadBack).run();
        verify(engine, never()).bind();

        OfflineSessions spareOffline = mock(OfflineSessions.class);
        ObjectProvider<GatewayReadBack> spareProvider = mock(ObjectProvider.class);
        SessionArtioLibraryConfiguration.EngineBinder spare =
                configuration.artioOeEngineBinder(engine, library, poller, "cold_spare", spareOffline, spareProvider);

        verify(spareOffline, never()).holdKnown();
        verify(spareProvider, never()).ifAvailable(any());
        spare.bindAtStart();
        verify(engine, never()).bind();
    }

    @Test
    @DisplayName("a deferred bind binds nothing at start; the bind waits for the library, then for the engine")
    void aDeferredBindWaitsUntilAsked() {
        new SessionArtioLibraryConfiguration.EngineBinder("oe", engine, library, true, 50L).bindAtStart();
        verify(engine, never()).bind();

        Reply<?> busy = reply(true, false);
        when(busy.isExecuting()).thenReturn(true, false);
        when(library.isConnected()).thenReturn(false, true);
        doReturn(busy).when(engine).bind();
        new SessionArtioLibraryConfiguration.EngineBinder("oe", engine, library, false, 5_000L).bindAtStart();
        verify(engine, times(1)).bind();
    }

    @Test
    @DisplayName("a refused bind is retried, and raised past the deadline with the engine's error")
    void aRefusedBindIsRetriedThenRaised() {
        when(library.isConnected()).thenReturn(true);
        Reply<?> refused = reply(false, true);
        IllegalStateException cause = new IllegalStateException("Address already in use");
        when(refused.error()).thenReturn(cause);
        Reply<?> bound = reply(true, false);
        doReturn(refused, bound).when(engine).bind();
        new SessionArtioLibraryConfiguration.EngineBinder("oe", engine, library, false, 5_000L)
                .bindWhenLibraryConnected();
        verify(engine, times(2)).bind();

        doReturn(refused).when(engine).bind();
        assertThatThrownBy(() -> new SessionArtioLibraryConfiguration.EngineBinder("oe", engine, library, false, 1L)
                .bindWhenLibraryConnected())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Artio[oe] could not bind its acceptor: " + cause)
                .hasCause(cause);
    }

    @Test
    @DisplayName("a bind refused without an error names the reply's state")
    @SuppressWarnings("unchecked")
    void aBindRefusedWithoutAnErrorNamesTheState() {
        when(library.isConnected()).thenReturn(true);
        Reply<Object> timedOut = (Reply<Object>) reply(false, false);
        when(timedOut.state()).thenReturn(Reply.State.TIMED_OUT);
        doReturn(timedOut).when(engine).bind();
        assertThatThrownBy(() -> new SessionArtioLibraryConfiguration.EngineBinder("oe", engine, library, false, 1L)
                .bindWhenLibraryConnected())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Artio[oe] could not bind its acceptor: TIMED_OUT");
    }

    @Test
    @DisplayName("an engine that takes no bind request, or a library that never connects, stops the start")
    void anEngineThatTakesNoBindOrALibraryThatNeverConnectsStopsTheStart() {
        when(library.isConnected()).thenReturn(true);
        doReturn(null).when(engine).bind();
        assertThatThrownBy(() -> new SessionArtioLibraryConfiguration.EngineBinder("oe", engine, library, false, 1L)
                .bindWhenLibraryConnected())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Artio[oe] engine took no bind request");

        FixLibrary never = mock(FixLibrary.class);
        assertThatThrownBy(() -> new SessionArtioLibraryConfiguration.EngineBinder("oe", engine, never, false, 1L)
                .bindAtStart())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Artio[oe] library did not connect within 1 ms; acceptor port left unbound");
    }

    @SuppressWarnings("unchecked")
    private static Reply<?> reply(final boolean completed, final boolean errored) {
        Reply<Object> reply = mock(Reply.class);
        when(reply.isExecuting()).thenReturn(false);
        when(reply.hasCompleted()).thenReturn(completed);
        when(reply.hasErrored()).thenReturn(errored);
        when(reply.state()).thenReturn(completed ? Reply.State.COMPLETED : Reply.State.ERRORED);
        return reply;
    }
}

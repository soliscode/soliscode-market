/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.membership;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.SessionsProperties;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.SessionRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/// T-0423: `MembershipBootstrap` seeds `market.firms[]` and their sessions, and bridges session
/// events into the session layer's registry and acceptor.
@Tag("unit")
class MembershipBootstrapTest {

    private static SessionsProperties sessions(final @Nullable String acceptorCompId) {
        return new SessionsProperties(null, null, null, 0, 0, 0, 0, acceptorCompId, List.of(), null);
    }

    private static SessionsProperties.SessionConfig session(final @Nullable String sender, final String target,
                                                            final @Nullable String type) {
        return new SessionsProperties.SessionConfig(sender, target, 30, true, null, type);
    }

    private static MembershipConfiguration.MembershipBootstrap bootstrap(
            final InMemoryMembershipService overlay, final @Nullable SessionRegistry registry,
            final @Nullable ArtioMarketAcceptor acceptor, final List<FirmsProperties.Firm> firms,
            final SessionsProperties sessions) {
        return new MembershipConfiguration.MembershipBootstrap(overlay, registry, acceptor,
                new FirmsProperties(firms), sessions);
    }

    @Test
    @DisplayName("firms get their own id or the next free one, and nameless entries are skipped")
    void firmIds() {
        InMemoryMembershipService overlay = new InMemoryMembershipService();
        List<FirmsProperties.Firm> firms = new ArrayList<>();
        firms.add(new FirmsProperties.Firm("FIRST", null, false, null));
        firms.add(null);
        firms.add(new FirmsProperties.Firm("FIVE", 5, true, null));
        firms.add(new FirmsProperties.Firm("AFTER_FIVE", null, false, null));
        firms.add(new FirmsProperties.Firm("TWO", 2, false, null));
        firms.add(new FirmsProperties.Firm("AFTER_ALL", null, false, null));
        bootstrap(overlay, null, null, firms, sessions(null)).seed();

        assertThat(overlay.findFirm(1)).get().extracting(Firm::name).isEqualTo("FIRST");
        assertThat(overlay.findFirm(5)).get().extracting(Firm::name, Firm::smpEnabled)
                .containsExactly("FIVE", true);
        assertThat(overlay.findFirm(6)).get().extracting(Firm::name).isEqualTo("AFTER_FIVE");
        assertThat(overlay.findFirm(2)).get().extracting(Firm::name).isEqualTo("TWO");
        assertThat(overlay.findFirm(7)).get().extracting(Firm::name).isEqualTo("AFTER_ALL");
        assertThat(overlay.allFirms()).hasSize(5);
    }

    @Test
    @DisplayName("a firm already present is kept, and no firms seeds nothing")
    void presentFirmIsKept() {
        InMemoryMembershipService overlay = new InMemoryMembershipService();
        overlay.applyFirmCreated(new Firm(1, "EXISTING", false, false, 0L, 0L), Principal.SYSTEM);
        bootstrap(overlay, null, null, List.of(new FirmsProperties.Firm("NEW", 1, true, null)), sessions(null))
                .seed();
        assertThat(overlay.findFirm(1)).get().extracting(Firm::name).isEqualTo("EXISTING");

        InMemoryMembershipService empty = new InMemoryMembershipService();
        new MembershipConfiguration.MembershipBootstrap(empty, null, null, new FirmsProperties(null),
                sessions(null)).seed();
        assertThat(empty.allFirms()).isEmpty();
    }

    @Test
    @DisplayName("sessions take the acceptor's CompID when they name no sender, and their session type")
    void sessionsAreSeeded() {
        InMemoryMembershipService overlay = new InMemoryMembershipService();
        List<SessionsProperties.SessionConfig> configs = new ArrayList<>();
        configs.add(session(null, "OE1", null));
        configs.add(null);
        configs.add(session("VENUE", "MD1", "market_data"));
        configs.add(session(null, "DC1", "DROP_COPY"));
        configs.add(session(null, "RFQ1", "rfq"));
        configs.add(session(null, "ODD", "SOMETHING"));
        configs.add(session(null, "OE1", "RFQ"));
        bootstrap(overlay, null, null, List.of(new FirmsProperties.Firm("F", 3, false, configs)),
                sessions("ACCEPTOR")).seed();

        assertThat(overlay.findSession("ACCEPTOR", "OE1")).get()
                .extracting(Session::firmId, Session::sessionType, Session::cancelOnDisconnect)
                .containsExactly(3, SessionType.ORDER_ENTRY, true);
        assertThat(overlay.findSession("VENUE", "MD1")).get().extracting(Session::sessionType)
                .isEqualTo(SessionType.MARKET_DATA);
        assertThat(overlay.findSession("ACCEPTOR", "DC1")).get().extracting(Session::sessionType)
                .isEqualTo(SessionType.DROP_COPY);
        assertThat(overlay.findSession("ACCEPTOR", "RFQ1")).get().extracting(Session::sessionType)
                .isEqualTo(SessionType.RFQ);
        assertThat(overlay.findSession("ACCEPTOR", "ODD")).get().extracting(Session::sessionType)
                .isEqualTo(SessionType.ORDER_ENTRY);
        assertThat(overlay.allSessions()).hasSize(5);
    }

    @Test
    @DisplayName("with no acceptor CompID set, sessions are on MARKET")
    void defaultAcceptorCompId() {
        InMemoryMembershipService overlay = new InMemoryMembershipService();
        bootstrap(overlay, null, null,
                List.of(new FirmsProperties.Firm("F", 3, false, List.of(session(null, "OE1", null)))),
                sessions(null)).seed();
        assertThat(overlay.findSession("MARKET", "OE1")).isPresent();
    }

    @Test
    @DisplayName("session events reach the registry, and a removal disconnects the session")
    void sessionEventsAreBridged() {
        InMemoryMembershipService overlay = new InMemoryMembershipService();
        SessionRegistry registry = new SessionRegistry();
        ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
        bootstrap(overlay, registry, acceptor,
                List.of(new FirmsProperties.Firm("F", 3, false, List.of(session(null, "OE1", "RFQ")))),
                sessions("ACCEPTOR")).seed();

        SessionRegistry.SessionInfo info = registry.get("ACCEPTOR", "OE1");
        assertThat(info).isNotNull();
        assertThat(info.firmId()).isEqualTo(3);
        assertThat(info.sessionType()).isEqualTo(SessionRegistry.SessionType.RFQ);

        Session seeded = overlay.findSession("ACCEPTOR", "OE1").orElseThrow();
        Session moved = new Session(seeded.targetCompId(), seeded.senderCompId(), 4, seeded.sessionType(),
                seeded.allowedInstrumentIds(), false, false, 0L, 0L, seeded.rfqRole(),
                seeded.rfqCancelOnDisconnect());
        overlay.applySessionUpdated(seeded, moved, Principal.SYSTEM);
        assertThat(registry.get("ACCEPTOR", "OE1")).extracting(SessionRegistry.SessionInfo::firmId)
                .isEqualTo(4);

        overlay.applySessionRemoved(moved, Principal.SYSTEM, "gone");
        verify(acceptor).disconnectSession("ACCEPTOR", "OE1", "Session removed by " + Principal.SYSTEM.name());
        assertThat(registry.get("ACCEPTOR", "OE1")).isNull();
    }

    @Test
    @DisplayName("T-0439: a firm session's protocol is seeded and reaches the registry, FIX when left out")
    void protocolIsSeeded() {
        InMemoryMembershipService overlay = new InMemoryMembershipService();
        SessionRegistry registry = new SessionRegistry();
        List<SessionsProperties.SessionConfig> configs = List.of(session(null, "FIX1", null),
                new SessionsProperties.SessionConfig(null, "BIN1", 0, true, null, null, null, null, null, null, null,
                        SessionProtocol.FIXP));
        bootstrap(overlay, registry, null, List.of(new FirmsProperties.Firm("F", 3, false, configs)),
                sessions("ACCEPTOR")).seed();

        assertThat(overlay.findSession("ACCEPTOR", "BIN1")).get().extracting(Session::protocol)
                .isEqualTo(SessionProtocol.FIXP);
        assertThat(overlay.findSession("ACCEPTOR", "FIX1")).get().extracting(Session::protocol)
                .isEqualTo(SessionProtocol.FIX);
        assertThat(registry.get("ACCEPTOR", "BIN1")).extracting(SessionRegistry.SessionInfo::protocol)
                .isEqualTo(SessionProtocol.FIXP);
    }

    @Test
    @DisplayName("T-0439: a firm session already seeded (from market_sessions) with another protocol, FIXP on "
            + "either side, refuses start-up")
    void protocolConflictWithTheTable() {
        InMemoryMembershipService overlay = new InMemoryMembershipService();
        overlay.applyFirmCreated(new Firm(3, "F", false, false, 0L, 0L), Principal.SYSTEM);
        overlay.applySessionAdded(new Session("BIN1", "ACCEPTOR", 3, SessionType.ORDER_ENTRY, Set.of(), true, false,
                0L, 0L, com.soliscode.market.api.RfqRole.BOTH, true, SessionProtocol.FIXP), Principal.SYSTEM);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> bootstrap(overlay, null, null,
                List.of(new FirmsProperties.Firm("F", 3, false, List.of(session(null, "BIN1", null)))),
                sessions("ACCEPTOR")).seed())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ACCEPTOR/BIN1 is declared FIXP and, in market.firms[].sessions[], FIX");
    }

    @Test
    @DisplayName("without a registry or acceptor a removal only removes the session")
    void removalWithoutSessionLayer() {
        InMemoryMembershipService overlay = new InMemoryMembershipService();
        bootstrap(overlay, null, null,
                List.of(new FirmsProperties.Firm("F", 3, false, List.of(session(null, "OE1", null)))),
                sessions("ACCEPTOR")).seed();
        AtomicBoolean later = new AtomicBoolean();
        overlay.onSessionRemoved((session, by, reason) -> later.set(true));
        Session seeded = overlay.findSession("ACCEPTOR", "OE1").orElseThrow();
        assertThatCode(() -> overlay.applySessionRemoved(seeded, Principal.SYSTEM, "gone"))
                .doesNotThrowAnyException();
        assertThat(later).isTrue();
    }
}

package com.soliscode.market.marketdata.sbe;

import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for {@link MembershipServiceEntitlements}.
///
/// Covers T-0103 acceptance criteria:
/// 1. authorised firm/session → `isAuthorised=true`,
/// 2. suspended firm or unauthorised instrument → `false`,
/// 3. unknown CompID → `false`.
///
/// Also covers parser robustness for the QuickFIX/J `SessionID.toString()`
/// format (including `BeginString:Sender->Target` with optional
/// `/SubID/LocationID` qualifiers) since the QFJ adapter (T-0101) will feed
/// those strings directly.
class MembershipServiceEntitlementsTest {

    private static final int FIRM_ID = 1;
    private static final int INSTRUMENT_ALLOWED = 42;
    private static final int INSTRUMENT_DENIED = 99;
    private static final String SENDER = "VENUE";
    private static final String TARGET = "FIRMA";
    private static final String SESSION_ID =
            "FIX.4.4:" + SENDER + "->" + TARGET;
    private static final Principal SYSTEM = Principal.SYSTEM;

    @Test
    void isAuthorised_authorisedFirmAndInstrument_returnsTrue() {
        InMemoryMembershipService membership = new InMemoryMembershipService();
        seedFirm(membership, FIRM_ID, false);
        seedSession(membership, SENDER, TARGET, FIRM_ID,
                Set.of(INSTRUMENT_ALLOWED), false);
        MembershipServiceEntitlements adapter =
                new MembershipServiceEntitlements(membership);

        assertThat(adapter.isAuthorised(SESSION_ID, INSTRUMENT_ALLOWED)).isTrue();
    }

    @Test
    void isAuthorised_emptyAllowList_meansAllInstrumentsAllowed() {
        InMemoryMembershipService membership = new InMemoryMembershipService();
        seedFirm(membership, FIRM_ID, false);
        seedSession(membership, SENDER, TARGET, FIRM_ID, Set.of(), false);
        MembershipServiceEntitlements adapter =
                new MembershipServiceEntitlements(membership);

        assertThat(adapter.isAuthorised(SESSION_ID, INSTRUMENT_ALLOWED)).isTrue();
        assertThat(adapter.isAuthorised(SESSION_ID, INSTRUMENT_DENIED)).isTrue();
    }

    @Test
    void isAuthorised_instrumentOutsideAllowList_returnsFalse() {
        InMemoryMembershipService membership = new InMemoryMembershipService();
        seedFirm(membership, FIRM_ID, false);
        seedSession(membership, SENDER, TARGET, FIRM_ID,
                Set.of(INSTRUMENT_ALLOWED), false);
        MembershipServiceEntitlements adapter =
                new MembershipServiceEntitlements(membership);

        assertThat(adapter.isAuthorised(SESSION_ID, INSTRUMENT_DENIED)).isFalse();
    }

    @Test
    void isAuthorised_firmSuspended_returnsFalse() {
        InMemoryMembershipService membership = new InMemoryMembershipService();
        seedFirm(membership, FIRM_ID, true);
        seedSession(membership, SENDER, TARGET, FIRM_ID,
                Set.of(INSTRUMENT_ALLOWED), false);
        MembershipServiceEntitlements adapter =
                new MembershipServiceEntitlements(membership);

        assertThat(adapter.isAuthorised(SESSION_ID, INSTRUMENT_ALLOWED)).isFalse();
    }

    @Test
    void isAuthorised_sessionRemoved_returnsFalse() {
        InMemoryMembershipService membership = new InMemoryMembershipService();
        seedFirm(membership, FIRM_ID, false);
        seedSession(membership, SENDER, TARGET, FIRM_ID,
                Set.of(INSTRUMENT_ALLOWED), true);
        MembershipServiceEntitlements adapter =
                new MembershipServiceEntitlements(membership);

        assertThat(adapter.isAuthorised(SESSION_ID, INSTRUMENT_ALLOWED)).isFalse();
    }

    @Test
    void isAuthorised_unknownCompId_returnsFalse() {
        InMemoryMembershipService membership = new InMemoryMembershipService();
        MembershipServiceEntitlements adapter =
                new MembershipServiceEntitlements(membership);

        assertThat(adapter.isAuthorised(SESSION_ID, INSTRUMENT_ALLOWED)).isFalse();
    }

    @Test
    void isAuthorised_firmRowMissing_returnsFalse() {
        // Session is registered but the owning firm was never added — defensive
        // guard against partial membership state during boot or replay.
        InMemoryMembershipService membership = new InMemoryMembershipService();
        seedSession(membership, SENDER, TARGET, FIRM_ID,
                Set.of(INSTRUMENT_ALLOWED), false);
        MembershipServiceEntitlements adapter =
                new MembershipServiceEntitlements(membership);

        assertThat(adapter.isAuthorised(SESSION_ID, INSTRUMENT_ALLOWED)).isFalse();
    }

    @Test
    void isAuthorised_malformedSessionId_returnsFalse() {
        InMemoryMembershipService membership = new InMemoryMembershipService();
        seedFirm(membership, FIRM_ID, false);
        seedSession(membership, SENDER, TARGET, FIRM_ID, Set.of(), false);
        MembershipServiceEntitlements adapter =
                new MembershipServiceEntitlements(membership);

        assertThat(adapter.isAuthorised("not-a-fix-session-id", INSTRUMENT_ALLOWED))
                .isFalse();
        assertThat(adapter.isAuthorised("", INSTRUMENT_ALLOWED)).isFalse();
    }

    @Test
    void parseSessionId_qfjFormat_extractsCompIds() {
        MembershipServiceEntitlements.SessionKey key =
                MembershipServiceEntitlements.parseSessionId("FIX.4.4:VENUE->FIRMA");

        assertThat(key).isNotNull();
        assertThat(key.senderCompId()).isEqualTo("VENUE");
        assertThat(key.targetCompId()).isEqualTo("FIRMA");
    }

    @Test
    void parseSessionId_withSubIdAndLocationId_stripsQualifiers() {
        MembershipServiceEntitlements.SessionKey key =
                MembershipServiceEntitlements.parseSessionId(
                        "FIX.4.4:VENUE/ORDER/NY->FIRMA/DESK1/LDN");

        assertThat(key).isNotNull();
        assertThat(key.senderCompId()).isEqualTo("VENUE");
        assertThat(key.targetCompId()).isEqualTo("FIRMA");
    }

    @Test
    void parseSessionId_withoutBeginString_extractsCompIds() {
        // Defensive — some test paths feed bare "Sender->Target" strings.
        MembershipServiceEntitlements.SessionKey key =
                MembershipServiceEntitlements.parseSessionId("VENUE->FIRMA");

        assertThat(key).isNotNull();
        assertThat(key.senderCompId()).isEqualTo("VENUE");
        assertThat(key.targetCompId()).isEqualTo("FIRMA");
    }

    @Test
    void parseSessionId_missingArrow_returnsNull() {
        assertThat(MembershipServiceEntitlements.parseSessionId("FIX.4.4:VENUE:FIRMA"))
                .isNull();
    }

    @Test
    void parseSessionId_emptyCompId_returnsNull() {
        assertThat(MembershipServiceEntitlements.parseSessionId("FIX.4.4:->FIRMA"))
                .isNull();
        assertThat(MembershipServiceEntitlements.parseSessionId("FIX.4.4:VENUE->"))
                .isNull();
    }

    private static void seedFirm(final InMemoryMembershipService membership,
                                 final int firmId,
                                 final boolean suspended) {
        Firm firm = new Firm(firmId, "FirmA", false, suspended, 0L, 0L);
        membership.applyFirmCreated(firm, SYSTEM);
        if (suspended) {
            // applyFirmCreated already accepts the suspended flag from the
            // record, so this branch is a sanity check rather than a mutation.
            // Firms seeded with suspended=true stay suspended.
        }
    }

    private static void seedSession(final InMemoryMembershipService membership,
                                    final String sender,
                                    final String target,
                                    final int firmId,
                                    final Set<Integer> allowedInstruments,
                                    final boolean removed) {
        Session session = new Session(target, sender, firmId,
                SessionType.MARKET_DATA, allowedInstruments,
                false, removed, 0L, 0L);
        membership.applySessionAdded(session, SYSTEM);
    }
}

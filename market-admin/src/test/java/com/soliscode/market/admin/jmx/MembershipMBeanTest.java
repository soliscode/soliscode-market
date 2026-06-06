package com.soliscode.market.admin.jmx;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MembershipMBeanTest {

    private static final Principal SYSTEM = new Principal("system", Set.of("VENUE_OPERATOR"), null);

    @SuppressWarnings("NullAway")
    private InMemoryMembershipService membershipService;
    @SuppressWarnings("NullAway")
    private MembershipMBean mbean;

    @BeforeEach
    void setUp() {
        membershipService = new InMemoryMembershipService();
        mbean = new MembershipMBean(membershipService);
    }

    // ------------------------------------------------------------------
    // counts
    // ------------------------------------------------------------------

    @Test
    void getFirmCount_empty_returnsZero() {
        assertThat(mbean.getFirmCount()).isEqualTo(0);
    }

    @Test
    void getFirmCount_withFirms_returnsCorrectCount() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);
        membershipService.applyFirmCreated(new Firm(2, "Beta", false, false, 0L, 0L), SYSTEM);

        assertThat(mbean.getFirmCount()).isEqualTo(2);
    }

    @Test
    void getAccountCount_withAccount_returnsOne() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);
        membershipService.applyAccountCreated(account(1, 1, "Acc1"), SYSTEM);

        assertThat(mbean.getAccountCount()).isEqualTo(1);
    }

    @Test
    void getSessionCount_withSession_returnsOne() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);
        membershipService.applySessionAdded(session("MKTC", "CLIENT1", 1), SYSTEM);

        assertThat(mbean.getSessionCount()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // summaries
    // ------------------------------------------------------------------

    @Test
    void getFirmSummary_withFirms_containsIdAndName() {
        membershipService.applyFirmCreated(new Firm(2, "Beta", false, false, 0L, 0L), SYSTEM);
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);

        String summary = mbean.getFirmSummary();

        assertThat(summary).contains("1|Alpha").contains("2|Beta");
        // sorted by id: Alpha before Beta
        assertThat(summary.indexOf("1|Alpha")).isLessThan(summary.indexOf("2|Beta"));
    }

    @Test
    void getAccountSummary_withAccount_containsIdAndName() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);
        membershipService.applyAccountCreated(account(1, 1, "Acc1"), SYSTEM);

        String summary = mbean.getAccountSummary();

        assertThat(summary).contains("1|1|Acc1");
    }

    @Test
    void getSessionSummary_withSession_containsCompIds() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);
        membershipService.applySessionAdded(session("MKTC", "CLIENT1", 1), SYSTEM);

        String summary = mbean.getSessionSummary();

        assertThat(summary).contains("MKTC/CLIENT1");
    }

    // ------------------------------------------------------------------
    // findFirm / findAccount
    // ------------------------------------------------------------------

    @Test
    void findFirm_found_returnsString() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);

        String result = mbean.findFirm(1);

        assertThat(result).doesNotContain("NOT_FOUND");
    }

    @Test
    void findFirm_notFound_returnsNotFound() {
        String result = mbean.findFirm(99);

        assertThat(result).contains("NOT_FOUND");
    }

    @Test
    void findAccount_found_returnsString() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);
        membershipService.applyAccountCreated(account(1, 1, "Acc1"), SYSTEM);

        String result = mbean.findAccount(1);

        assertThat(result).doesNotContain("NOT_FOUND");
    }

    @Test
    void findAccount_notFound_returnsNotFound() {
        String result = mbean.findAccount(99);

        assertThat(result).contains("NOT_FOUND");
    }

    // ------------------------------------------------------------------
    // suspendFirm
    // ------------------------------------------------------------------

    @Test
    void suspendFirm_success_returnsOk() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);

        String result = mbean.suspendFirm(1, "compliance");

        assertThat(result).isEqualTo("OK");
    }

    @Test
    void suspendFirm_missingReason_returnsError() {
        String result = mbean.suspendFirm(1, "");

        assertThat(result).startsWith("ERROR");
    }

    @Test
    void suspendFirm_nullReason_returnsError() {
        String result = mbean.suspendFirm(1, null);

        assertThat(result).startsWith("ERROR");
    }

    @Test
    void suspendFirm_serviceException_returnsError() {
        MembershipService mockService = Mockito.mock(MembershipService.class);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("already suspended"));
        Mockito.when(mockService.suspendFirm(Mockito.anyInt(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        MembershipMBean errorMbean = new MembershipMBean(mockService);

        String result = errorMbean.suspendFirm(1, "reason");

        assertThat(result).startsWith("ERROR");
    }

    // ------------------------------------------------------------------
    // resumeFirm
    // ------------------------------------------------------------------

    @Test
    void resumeFirm_success_returnsOk() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", true, false, 0L, 0L), SYSTEM);

        String result = mbean.resumeFirm(1, "cleared");

        assertThat(result).isEqualTo("OK");
    }

    @Test
    void resumeFirm_missingReason_returnsError() {
        String result = mbean.resumeFirm(1, "   ");

        assertThat(result).startsWith("ERROR");
    }

    @Test
    void resumeFirm_serviceException_returnsError() {
        MembershipService mockService = Mockito.mock(MembershipService.class);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("not found"));
        Mockito.when(mockService.resumeFirm(Mockito.anyInt(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        MembershipMBean errorMbean = new MembershipMBean(mockService);

        String result = errorMbean.resumeFirm(1, "reason");

        assertThat(result).startsWith("ERROR");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static Account account(final int id, final int firmId, final String name) {
        return new Account(id, firmId, name, false, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
    }

    private static Session session(final String sender, final String target, final int firmId) {
        return new Session(target, sender, firmId, SessionType.ORDER_ENTRY,
                Set.of(), false, false, 0L, 0L);
    }
}

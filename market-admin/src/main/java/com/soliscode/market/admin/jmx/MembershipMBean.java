/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.jmx;

import java.util.Comparator;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;
import org.springframework.jmx.export.annotation.ManagedAttribute;
import org.springframework.jmx.export.annotation.ManagedOperation;
import org.springframework.jmx.export.annotation.ManagedOperationParameter;
import org.springframework.jmx.export.annotation.ManagedOperationParameters;
import org.springframework.jmx.export.annotation.ManagedResource;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;

/// JMX MBean facade for `MembershipService`. Feature 031 Phase 6.
///
/// Exposes read-only queries (list/find) and firm suspension via JMX for
/// operators using legacy JMX tooling. Write mutations (create/update/close)
/// are intentionally excluded from the JMX surface — they require rich JSON
/// bodies and are better served by the admin REST API.
///
/// Thread safety: all operations delegate to the thread-safe `MembershipService`.
@ManagedResource(
        objectName = "com.soliscode.market:type=Membership,name=MembershipService",
        description = "Membership service (firms, accounts, sessions) — Feature 031 Phase 6")
public class MembershipMBean {

    private final MembershipService membershipService;

    /// Creates the MBean with the underlying service.
    ///
    /// @param membershipServiceArg the membership service to expose
    public MembershipMBean(final MembershipService membershipServiceArg) {
        this.membershipService = membershipServiceArg;
    }

    /// Returns the number of registered firms.
    ///
    /// @return firm count
    @ManagedAttribute(description = "Number of registered firms (active + suspended)")
    public int getFirmCount() {
        return membershipService.allFirms().size();
    }

    /// Returns the number of registered accounts.
    ///
    /// @return account count
    @ManagedAttribute(description = "Number of registered accounts (active + closed)")
    public int getAccountCount() {
        return membershipService.allAccounts().size();
    }

    /// Returns the number of registered sessions.
    ///
    /// @return session count
    @ManagedAttribute(description = "Number of registered sessions (active + removed)")
    public int getSessionCount() {
        return membershipService.allSessions().size();
    }

    /// Returns a summary of all firms (one line per firm: id, name, suspended status).
    ///
    /// @return formatted firm list
    @ManagedAttribute(description = "All firms — id|name|suspended per line")
    public String getFirmSummary() {
        return membershipService.allFirms().stream()
                .sorted(Comparator.comparingInt(Firm::id))
                .map(f -> f.id() + "|" + f.name() + "|suspended=" + f.suspended())
                .collect(Collectors.joining("\n"));
    }

    /// Returns a summary of all accounts.
    ///
    /// @return formatted account list
    @ManagedAttribute(description = "All accounts — id|firmId|name|closed per line")
    public String getAccountSummary() {
        return membershipService.allAccounts().stream()
                .sorted(Comparator.comparingInt(Account::id))
                .map(a -> a.id() + "|" + a.firmId() + "|" + a.name() + "|closed=" + a.closed())
                .collect(Collectors.joining("\n"));
    }

    /// Returns a summary of all sessions.
    ///
    /// @return formatted session list
    @ManagedAttribute(description = "All sessions — sender/target|firmId|type|removed per line")
    public String getSessionSummary() {
        return membershipService.allSessions().stream()
                .sorted(Comparator.comparing(Session::targetCompId))
                .map(s -> s.senderCompId() + "/" + s.targetCompId()
                         + "|firmId=" + s.firmId()
                         + "|" + s.sessionType()
                         + "|removed=" + s.removed())
                .collect(Collectors.joining("\n"));
    }

    /// Looks up a firm by id.
    ///
    /// @param firmId firm id
    /// @return formatted firm detail, or "NOT_FOUND"
    @ManagedOperation(description = "Find a firm by id")
    @ManagedOperationParameters(
            @ManagedOperationParameter(name = "firmId", description = "Firm id"))
    public String findFirm(final int firmId) {
        Optional<Firm> maybeF = membershipService.findFirm(firmId);
        return maybeF.map(Object::toString).orElse("NOT_FOUND: firm " + firmId);
    }

    /// Looks up an account by id.
    ///
    /// @param accountId account id
    /// @return formatted account detail, or "NOT_FOUND"
    @ManagedOperation(description = "Find an account by id")
    @ManagedOperationParameters(
            @ManagedOperationParameter(name = "accountId", description = "Account id"))
    public String findAccount(final int accountId) {
        Optional<Account> maybeA = membershipService.findAccount(accountId);
        return maybeA.map(Object::toString).orElse("NOT_FOUND: account " + accountId);
    }

    /// Suspends a firm. Equivalent to `POST /admin/firms/{id}/suspend`.
    ///
    /// @param firmId firm id
    /// @param reason mandatory non-blank reason for audit
    /// @return "OK" or error message
    @ManagedOperation(description = "Suspend a firm (same as POST /admin/firms/{id}/suspend)")
    @ManagedOperationParameters({
            @ManagedOperationParameter(name = "firmId", description = "Firm id"),
            @ManagedOperationParameter(name = "reason", description = "Mandatory reason for audit")
    })
    public String suspendFirm(final int firmId, final @Nullable String reason) {
        if (reason == null || reason.isBlank()) {
            return "ERROR: reason is mandatory";
        }
        try {
            membershipService.suspendFirm(firmId, jmxPrincipal(), reason)
                    .get(5, TimeUnit.SECONDS);
            return "OK";
        } catch (final ExecutionException ex) {
            return "ERROR: " + ex.getCause();
        } catch (final TimeoutException ex) {
            return "ERROR: timed out";
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "ERROR: interrupted";
        }
    }

    /// Resumes a suspended firm. Equivalent to `POST /admin/firms/{id}/resume`.
    ///
    /// @param firmId firm id
    /// @param reason mandatory non-blank reason for audit
    /// @return "OK" or error message
    @ManagedOperation(description = "Resume a suspended firm (same as POST /admin/firms/{id}/resume)")
    @ManagedOperationParameters({
            @ManagedOperationParameter(name = "firmId", description = "Firm id"),
            @ManagedOperationParameter(name = "reason", description = "Mandatory reason for audit")
    })
    public String resumeFirm(final int firmId, final String reason) {
        if (reason == null || reason.isBlank()) {
            return "ERROR: reason is mandatory";
        }
        try {
            membershipService.resumeFirm(firmId, jmxPrincipal(), reason)
                    .get(5, TimeUnit.SECONDS);
            return "OK";
        } catch (final ExecutionException ex) {
            return "ERROR: " + ex.getCause();
        } catch (final TimeoutException ex) {
            return "ERROR: timed out";
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "ERROR: interrupted";
        }
    }

    private static Principal jmxPrincipal() {
        return new Principal("jmx", Set.of("VENUE_OPERATOR"), "jmx:local");
    }
}

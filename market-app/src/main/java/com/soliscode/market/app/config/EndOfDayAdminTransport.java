/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.DateTimeException;
import java.time.LocalDate;

import com.soliscode.market.admin.SimpleAdminResponse;
import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.transport.admin.AdminTransport;

/// Where the admin command `END_OF_DAY` goes (T-0238): the end-of-day run of this process.
///
/// `parameter` carries the business date as `YYYYMMDD`; 0 stands for the latest trading day
/// that has ended. The answer's payload is
/// `{"businessDate":"…","outcome":"COMPLETED"|"ALREADY_COMPLETED","detail":"…"}`; a run that
/// did not complete is answered as an error.
public final class EndOfDayAdminTransport implements AdminTransport {

    private static final long DATE_PART = 100L;

    private final EndOfDayRun endOfDay;

    /// Creates the transport.
    ///
    /// @param endOfDayArg the end-of-day run
    public EndOfDayAdminTransport(final EndOfDayRun endOfDayArg) {
        this.endOfDay = endOfDayArg;
    }

    @Override
    public AdminResponse send(final AdminCommand command) {
        LocalDate businessDate;
        long encoded = command.parameter();
        if (encoded == 0L) {
            businessDate = endOfDay.defaultBusinessDate();
        } else {
            try {
                businessDate = LocalDate.of((int) (encoded / (DATE_PART * DATE_PART)),
                        (int) (encoded / DATE_PART % DATE_PART), (int) (encoded % DATE_PART));
            } catch (final DateTimeException e) {
                return SimpleAdminResponse.badRequest(command.correlationId(),
                        "parameter " + encoded + " is not a date (YYYYMMDD)");
            }
        }
        EndOfDayRun.Result result = endOfDay.run(businessDate, "operator",
                "admin command, correlationId " + command.correlationId());
        if (result.outcome() == EndOfDayRun.Outcome.FAILED) {
            return SimpleAdminResponse.error(command.correlationId(),
                    "end of day for " + businessDate + " did not complete: " + result.detail());
        }
        String payload = "{\"businessDate\":\"" + result.businessDate() + "\",\"outcome\":\"" + result.outcome()
                + "\",\"detail\":\"" + result.detail().replace("\"", "'") + "\"}";
        // T-0523 (ADR 061): a close that a shard has not reported yet is accepted (HTTP 202); the rest follows
        int status = result.outcome() == EndOfDayRun.Outcome.WAITING ? AdminResponseStatus.ACCEPTED.wireValue()
                : AdminResponseStatus.OK.wireValue();
        return new SimpleAdminResponse(status, command.correlationId(), 0L, payload);
    }

    @Override
    public String targetName() {
        return "end-of-day";
    }

    @Override
    public void close() {
        // Nothing to release.
    }
}

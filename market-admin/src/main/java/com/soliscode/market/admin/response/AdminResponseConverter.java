/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.response;

import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;

/// Converts AdminResponse to `ResponseEntity<AdminResponseBody>` (success) or
/// `ResponseEntity<AdminErrorBody>` (error).
///
/// HTTP status mapping:
///
///   - OK (0) → 200 OK
///   - ERROR (1) → 500 Internal Server Error
///   - INVALID_STATE (2) → 409 Conflict
///   - NOT_FOUND (3) → 404 Not Found
///   - TIMEOUT (4) → 504 Gateway Timeout
///   - NOT_LEADER (5) → 503 Service Unavailable
///   - UNAUTHORIZED (6) → 401 Unauthorized
///   - BAD_REQUEST (7) → 400 Bad Request
///   - RATE_LIMITED (8) → 429 Too Many Requests
///
///
/// Thread safety: stateless.
public class AdminResponseConverter implements VenueClockAware {

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates an AdminResponseConverter.
    public AdminResponseConverter() {}

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    /// Converts an AdminResponse to a Spring ResponseEntity.
    ///
    /// @param response the AdminResponse from the target process
    /// @param commandName the human-readable command name for the success body
    /// @param instrumentSymbol nullable; included in success body when applicable
    ///
    /// @return ResponseEntity with appropriate status code and body
    public ResponseEntity<?> toResponseEntity(
            final AdminResponse response,
            final String commandName,
            final @Nullable String instrumentSymbol) {

        int status = response.status();

        if (status == AdminResponseStatus.OK.wireValue()) {
            AdminResponseBody body = new AdminResponseBody(
                "OK",
                commandName,
                instrumentSymbol,
                response.sequenceNumber(),
                venueClock.millis()
            );
            return ResponseEntity.ok(body);
        }

        HttpStatus httpStatus = mapToHttpStatus(status);
        String statusName = resolveStatusName(status);
        AdminErrorBody body = new AdminErrorBody(
            statusName,
            String.valueOf(status),
            response.payload().isBlank() ? statusName : response.payload()
        );
        return ResponseEntity.status(httpStatus).body(body);
    }

    /// T-0190: converts a query response, returning the handler's JSON payload as the body on
    /// success (the command body of [#toResponseEntity] drops it). Errors are converted as by
    /// [#toResponseEntity].
    ///
    /// @param response the query response
    /// @param commandName the command name, for error bodies
    /// @return the JSON payload on success, else the error entity
    public ResponseEntity<?> toQueryResponseEntity(final AdminResponse response, final String commandName) {
        if (response.status() == AdminResponseStatus.OK.wireValue() && !response.payload().isBlank()) {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(response.payload());
        }
        if (response.status() == AdminResponseStatus.ACCEPTED.wireValue() && !response.payload().isBlank()) {
            // T-0588: queued for the process that applies it
            return ResponseEntity.accepted().contentType(MediaType.APPLICATION_JSON).body(response.payload());
        }
        return toResponseEntity(response, commandName, null);
    }

    private HttpStatus mapToHttpStatus(final int status) {
        return switch (status) {
            case 1 -> HttpStatus.INTERNAL_SERVER_ERROR;   // ERROR
            case 2 -> HttpStatus.CONFLICT;                 // INVALID_STATE
            case 3 -> HttpStatus.NOT_FOUND;                // NOT_FOUND
            case 4 -> HttpStatus.GATEWAY_TIMEOUT;          // TIMEOUT
            case 5 -> HttpStatus.SERVICE_UNAVAILABLE;      // NOT_LEADER
            case 6 -> HttpStatus.UNAUTHORIZED;             // UNAUTHORIZED
            case 7 -> HttpStatus.BAD_REQUEST;              // BAD_REQUEST
            case 8 -> HttpStatus.TOO_MANY_REQUESTS;        // RATE_LIMITED
            case 9 -> HttpStatus.ACCEPTED;                 // ACCEPTED (T-0588)
            case 10 -> HttpStatus.SERVICE_UNAVAILABLE;     // UNAVAILABLE (T-0588)
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }

    private String resolveStatusName(final int status) {
        for (final AdminResponseStatus s : AdminResponseStatus.values()) {
            if (s.wireValue()
                == status) {
                return s.name();
            }
        }
        return "UNKNOWN";
    }
}

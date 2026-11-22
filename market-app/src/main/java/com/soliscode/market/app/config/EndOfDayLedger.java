/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// The record of the last business date for which end of day was completed (ADR-040 decision
/// 5): what makes the end-of-day run happen once per business date, across restarts.
///
/// With a directory it is one small file, `end-of-day.last`, holding the date, replaced
/// atomically. Without one it lasts as long as the process.
///
/// Thread safety: safe for concurrent use.
public final class EndOfDayLedger {

    private static final Logger LOG = LoggerFactory.getLogger(EndOfDayLedger.class);
    private static final String FILE_NAME = "end-of-day.last";

    private final @Nullable Path file;
    private @Nullable LocalDate lastCompleted;

    /// Creates a ledger.
    ///
    /// @param directory where the record is kept, or `null` to keep it in memory only
    public EndOfDayLedger(final @Nullable Path directory) {
        this.file = directory == null ? null : directory.resolve(FILE_NAME);
        this.lastCompleted = read();
    }

    /// Whether the record survives a restart.
    ///
    /// @return `true` if it is kept in a file
    public boolean isDurable() {
        return file != null;
    }

    /// The last business date for which end of day was completed.
    ///
    /// @return the date, or `null` if none is recorded
    public synchronized @Nullable LocalDate lastCompleted() {
        return lastCompleted;
    }

    /// Whether end of day was completed for `businessDate` or a later date.
    ///
    /// @param businessDate the business date
    /// @return `true` if nothing is left to do for it
    public synchronized boolean isCompleted(final LocalDate businessDate) {
        return lastCompleted != null && !lastCompleted.isBefore(businessDate);
    }

    /// Records that end of day was completed for `businessDate`. An earlier date than the one
    /// recorded changes nothing.
    ///
    /// @param businessDate the business date
    public synchronized void markCompleted(final LocalDate businessDate) {
        if (isCompleted(businessDate)) {
            return;
        }
        lastCompleted = businessDate;
        Path target = file;
        if (target == null) {
            return;
        }
        try {
            Files.createDirectories(target.getParent());
            Path temp = target.resolveSibling(FILE_NAME + ".tmp");
            Files.writeString(temp, businessDate.toString(), StandardCharsets.UTF_8);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            LOG.error("End-of-day ledger: could not record {} in {}; it is recorded in memory only",
                    businessDate, target, e);
        }
    }

    /// Forgets the record, in memory and on disk. For the test reset between system tests, which
    /// move the venue clock back and forth across business dates.
    public synchronized void reset() {
        lastCompleted = null;
        Path target = file;
        if (target != null) {
            try {
                Files.deleteIfExists(target);
            } catch (final IOException e) {
                LOG.warn("End-of-day ledger: could not delete {}", target, e);
            }
        }
    }

    private @Nullable LocalDate read() {
        Path source = file;
        if (source == null || !Files.exists(source)) {
            return null;
        }
        try {
            return LocalDate.parse(Files.readString(source, StandardCharsets.UTF_8).trim());
        } catch (final IOException | DateTimeParseException e) {
            LOG.error("End-of-day ledger: {} cannot be read; treated as empty", source, e);
            return null;
        }
    }
}

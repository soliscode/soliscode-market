/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.etcd;

/// Thrown by the etcd-backed stores when a read, write or lease call fails: the call was interrupted, timed out,
/// failed in etcd, or its value could not be read or written as JSON. The cause carries the underlying error.
public final class EtcdStoreException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /// Creates an exception with the given detail message and cause.
    ///
    /// @param message what the store was doing when the call failed
    /// @param cause the underlying failure
    public EtcdStoreException(final String message, final Throwable cause) {
        super(message, cause);
    }
}

package com.soliscode.market.admin.response;

/// JSON error response body for admin REST endpoints.
///
/// @param status human-readable status name
/// @param code numeric status code as a string
/// @param message descriptive error message
public record AdminErrorBody(
    String status,
    String code,
    String message
) {}

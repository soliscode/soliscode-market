package com.soliscode.market.api;

import java.time.Duration;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// Request DTO for `InstrumentGroupService.createGroup(...)`.
///
/// All group-level fields are nullable; null means "no override at the
/// group tier" and resolution falls through to the venue default for
/// instruments assigned to this group.
///
/// @param groupId               unique non-blank group identifier
/// @param name                  operator-readable group name
/// @param tradingScheduleJson   optional schedule override (opaque JSON)
/// @param rfqQuoteWindow        optional RFQ quote-window override
/// @param rfqDealers            optional RFQ dealer allow-list
/// @param priceBandJson         optional price-band override (opaque JSON)
/// @param riskLimits            optional risk-limit overrides
/// @param sessionTypeEligibility optional session-type eligibility
public record NewGroupRequest(
        String groupId,
        String name,
        @Nullable String tradingScheduleJson,
        @Nullable Duration rfqQuoteWindow,
        @Nullable Set<String> rfqDealers,
        @Nullable String priceBandJson,
        @Nullable RiskLimitsConfig riskLimits,
        @Nullable Set<TradingMode> sessionTypeEligibility
) {}

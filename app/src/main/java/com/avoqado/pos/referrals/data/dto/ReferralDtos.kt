package com.avoqado.pos.referrals.data.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * DTOs for the C2C referrals flow (Plan 5B — Android POS Referral Capture).
 *
 * Mirrors the TPV implementation (Plan 5A) so the backend contract is shared.
 * Endpoint (venue-scoped, `/api/v1/` prefix added by Retrofit base URL):
 * - POST /dashboard/venues/{venueId}/referrals/validate
 *
 * Auth is Bearer token (added by [com.avoqado.pos.core.data.network.AuthInterceptor]).
 *
 * Validate requires `newCustomerId`: the backend evaluates the
 * EXISTING_CUSTOMER rule against this customer's prior orders in the same
 * venue, so the POS must have a customer selected on the cart before the
 * cashier can validate a referral code.
 *
 * See: avoqado-server/src/schemas/dashboard/referrals.schemas.ts
 */
@Serializable
data class ReferralValidateRequest(
    val referralCode: String,
    val newCustomerId: String,
)

/**
 * Mirrors `ValidationResult` in
 * avoqado-server/src/services/referrals/referralCapture.service.ts.
 *
 * Success:
 * ```json
 * {
 *   "valid": true,
 *   "referrer": { "id": "cust_xxx", "firstName": "Ana", "lastName": "López" },
 *   "discountPercent": 10
 * }
 * ```
 *
 * Rejection:
 * ```json
 * { "valid": false, "reason": "EXISTING_CUSTOMER" }
 * ```
 */
@Serializable
data class ReferralValidateResponse(
    val valid: Boolean,
    val reason: String? = null,
    val referrer: ReferrerDto? = null,
    val discountPercent: Int? = null,
)

@Serializable
data class ReferrerDto(
    val id: String,
    val firstName: String? = null,
    val lastName: String? = null,
)

package com.avoqado.pos.referrals.data.api

import com.avoqado.pos.referrals.data.dto.ReferralValidateRequest
import com.avoqado.pos.referrals.data.dto.ReferralValidateResponse
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.http.Path

/**
 * Retrofit service for the C2C referral program (Plan 5B).
 *
 * **Base URL:** Inherits `/api/v1/` from the project's [retrofit2.Retrofit]
 * instance (see [com.avoqado.pos.core.di.NetworkModule]).
 *
 * **Auth:** Bearer token via [com.avoqado.pos.core.data.network.AuthInterceptor].
 *
 * **Endpoint:** POST /dashboard/venues/{venueId}/referrals/validate — no side effects.
 *
 * The referral itself is recorded by the SERVER when the sale is created (`referralCode`, hz:f0195707:D2).
 *
 * See backend router: avoqado-server/src/routes/dashboard/referrals.routes.ts
 */
interface ReferralsApiService {

    /**
     * Validates a referral code without persisting anything. Used by the
     * checkout screen to give the cashier immediate feedback before charging.
     *
     * **Success codes:**
     * - 200: `valid=true` with `referrer` + `discountPercent`, or `valid=false`
     *   with a structured `reason`.
     *
     * **Error codes:**
     * - 401: auth missing/expired (handled by the network layer)
     * - 403: missing `referral:read` permission
     * - 404: venue not found
     */
    @POST("dashboard/venues/{venueId}/referrals/validate")
    suspend fun validate(
        @Path("venueId") venueId: String,
        @Body request: ReferralValidateRequest,
    ): Response<ReferralValidateResponse>
}

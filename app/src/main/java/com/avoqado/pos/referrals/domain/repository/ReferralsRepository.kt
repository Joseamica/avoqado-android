package com.avoqado.pos.referrals.domain.repository

import com.avoqado.pos.referrals.domain.model.ValidationResult

/**
 * Domain-side gateway to the referrals endpoints (Plan 5B).
 *
 * Uses Kotlin stdlib [kotlin.Result] (same pattern as
 * [com.avoqado.pos.customers.data.CustomersRepository] and the coupon
 * validation path in [com.avoqado.pos.pos.data.DiscountsRepository]).
 */
interface ReferralsRepository {

    /**
     * No-side-effect validation of [referralCode] for [newCustomerId] in
     * [venueId]. Network/HTTP failures surface as [Result.failure]; backend
     * rejections surface as `Result.success(ValidationResult.Invalid)`.
     */
    suspend fun validate(
        venueId: String,
        referralCode: String,
        newCustomerId: String,
    ): Result<ValidationResult>
}

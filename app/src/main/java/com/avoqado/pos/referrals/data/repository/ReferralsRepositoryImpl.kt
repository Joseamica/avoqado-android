package com.avoqado.pos.referrals.data.repository

import android.util.Log
import com.avoqado.pos.referrals.data.api.ReferralsApiService
import com.avoqado.pos.referrals.data.dto.ReferralValidateRequest
import com.avoqado.pos.referrals.data.dto.ReferralValidateResponse
import com.avoqado.pos.referrals.domain.model.ValidationResult
import com.avoqado.pos.referrals.domain.repository.ReferralsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Default [ReferralsRepository] backed by Retrofit. Maps HTTP responses to
 * the strongly-typed [ValidationResult] sealed class.
 */
@Singleton
class ReferralsRepositoryImpl @Inject constructor(
    private val api: ReferralsApiService,
) : ReferralsRepository {

    override suspend fun validate(
        venueId: String,
        referralCode: String,
        newCustomerId: String,
    ): Result<ValidationResult> = withContext(Dispatchers.IO) {
        runCatching {
            Log.d(TAG, "validate code=$referralCode customer=$newCustomerId venue=$venueId")
            val response = api.validate(
                venueId = venueId,
                request = ReferralValidateRequest(
                    referralCode = referralCode.trim().uppercase(),
                    newCustomerId = newCustomerId,
                ),
            )
            if (!response.isSuccessful) {
                throw IllegalStateException(
                    "HTTP ${response.code()} validating referral code",
                )
            }
            val body = response.body()
                ?: throw IllegalStateException("Empty validate response body")
            body.toDomain()
        }.onFailure { e ->
            Log.e(TAG, "validate failed", e)
        }
    }

    companion object {
        private const val TAG = "🎁 Referrals"
    }
}

private fun ReferralValidateResponse.toDomain(): ValidationResult {
    if (valid) {
        val name = listOfNotNull(referrer?.firstName, referrer?.lastName)
            .joinToString(" ")
            .trim()
            .ifEmpty { "Cliente" }
        return ValidationResult.Valid(
            referrerName = name,
            discountPercent = discountPercent ?: 0,
            referrerCustomerId = referrer?.id.orEmpty(),
        )
    }
    return ValidationResult.Invalid(reason.toReason())
}

private fun String?.toReason(): ValidationResult.Reason = when (this) {
    "PROGRAM_INACTIVE" -> ValidationResult.Reason.PROGRAM_INACTIVE
    "CODE_NOT_FOUND" -> ValidationResult.Reason.CODE_NOT_FOUND
    "SELF_REFERRAL" -> ValidationResult.Reason.SELF_REFERRAL
    "EXISTING_CUSTOMER" -> ValidationResult.Reason.EXISTING_CUSTOMER
    else -> ValidationResult.Reason.UNKNOWN
}

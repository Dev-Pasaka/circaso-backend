package com.circaso.identity.domain.usecases

import com.circaso.identity.api.AccountKind
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.VerifiedPhone
import com.circaso.identity.domain.repositories.AccountRepository
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/**
 * For payments: the number a person's own top-up is paid from (2027-01-01). Null unless the account is an active
 * person's; an account only ever has a number that was verified.
 */
class GetVerifiedPhone(private val accounts: AccountRepository) {
    suspend operator fun invoke(userId: UserId): Resource<VerifiedPhone?> {
        val account = accounts.find(userId) ?: return Resource.success(null)
        if (account.status != AccountStatus.ACTIVE || account.kind != AccountKind.PERSON) return Resource.success(null)
        return Resource.success(account.phone?.let(::VerifiedPhone))
    }
}

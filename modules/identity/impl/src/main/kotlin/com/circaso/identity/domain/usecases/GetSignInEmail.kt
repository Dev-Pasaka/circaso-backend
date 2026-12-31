package com.circaso.identity.domain.usecases

import com.circaso.identity.api.AccountKind
import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.SignInEmail
import com.circaso.identity.domain.models.ProviderLink
import com.circaso.identity.domain.repositories.AccountRepository
import com.circaso.identity.domain.repositories.ProviderRepository
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/**
 * For other modules: the email to give a payment partner the user agreed to (decision 2026-12-31). Null unless the
 * account is an active person's with a linked sign-in whose email the provider verified.
 */
class GetSignInEmail(private val accounts: AccountRepository, private val providers: ProviderRepository) {
    suspend operator fun invoke(userId: UserId): Resource<SignInEmail?> {
        val account = accounts.find(userId) ?: return Resource.success(null)
        if (account.status != AccountStatus.ACTIVE || account.kind != AccountKind.PERSON) return Resource.success(null)

        val email =
            providers
                .links(userId)
                .filter { it.emailVerified && !it.email.isNullOrBlank() }
                .minWithOrNull(EARLIEST_LINKED)
                ?.email
        return Resource.success(email?.let(::SignInEmail))
    }

    private companion object {
        /** An account has at most one login per provider, so the provider's name settles two linked at one instant. */
        val EARLIEST_LINKED = compareBy<ProviderLink>({ it.linkedAt }, { it.provider.name })
    }
}

package com.circaso.payments.presentation.events

import com.circaso.identity.api.AccountDeleted
import com.circaso.payments.presentation.services.PartnerKycService
import com.circaso.shared.DomainException
import com.circaso.shared.EventEnvelope
import com.circaso.shared.EventHandler
import com.circaso.shared.EventSubscription
import com.circaso.shared.Resource
import com.circaso.shared.decode

/**
 * Payments' consumer group on `events:identity`: once an account is deleted for good, where its person stood with the
 * partners' identity checks is forgotten. Orders and consents stay (payments.md → What a deletion leaves). Safe to run
 * twice; one that fails throws, so the event is retried.
 */
class IdentityEventHandler(private val checks: PartnerKycService) {
    fun subscription() =
        EventSubscription(
            group = "payments",
            stream = EventEnvelope.streamOf("identity"),
            handlers = mapOf(AccountDeleted.TYPE to EventHandler { accountDeleted(it) }),
        )

    private suspend fun accountDeleted(envelope: EventEnvelope) {
        val result = checks.accountDeleted(envelope.decode<AccountDeleted>().userId)
        if (result is Resource.Error) throw DomainException(result.error, result.cause)
    }
}

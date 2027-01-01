package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PaymentPartnerNotifications
import com.circaso.integrations.api.WebhookVendor
import com.circaso.shared.Network
import com.circaso.shared.Resource
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.time.Instant

/**
 * Fonbnk's webhook at `/v1/hooks/fonbnk`. A verified delivery is only a doorbell: the order's id and our own reference
 * go to [notifications], and what happened is read from Fonbnk's API. That is also what makes a replay harmless, since
 * Fonbnk sends no time ([sentAt] is null): it can only cause another read.
 *
 * **The signature** is not an HMAC: `x-signature` is the hex SHA-256 of the raw body followed by the hex SHA-256 of the
 * secret. With no [secret] every delivery is refused.
 *
 * The gateway waits for the bell to be answered ([answersAfterTranslation]). When it can't be, the answer is an error
 * and Fonbnk delivers again, up to ten times. [notifications] is looked up on each delivery: the payments module binds
 * it, integrations never depend on it, and until something is bound every order's delivery is refused in this way.
 */
class FonbnkWebhook(private val secret: String?, private val notifications: () -> PaymentPartnerNotifications?) :
    WebhookVendor {
    private val log = LoggerFactory.getLogger(FonbnkWebhook::class.java)

    override val name: String = FonbnkPartner.NAME

    override val answersAfterTranslation: Boolean = true

    override suspend fun verifySignature(headers: Map<String, String>, body: ByteArray): Boolean {
        if (secret == null) {
            log.warn("fonbnk webhook refused: no webhook secret")
            return false
        }
        val given = headers[SIGNATURE_HEADER]?.trim()?.lowercase() ?: return false
        return MessageDigest.isEqual(signatureOf(body, secret).toByteArray(), given.toByteArray())
    }

    override fun sentAt(headers: Map<String, String>, body: ByteArray): Instant? = null

    /**
     * The time is part of it because a status can come back: the id and the status alone would drop a real change. Only
     * an order's change has an id: another event about the same order would otherwise claim it, and be taken for it.
     */
    override fun deliveryId(headers: Map<String, String>, body: ByteArray): String? {
        val text = body.decodeToString()
        if (readOrNull(HookKind.serializer(), text)?.event != ORDER_CHANGED) return null
        val order = orderIn(text) ?: return null
        val parts = listOf(order.id, order.status, order.updatedAt)
        return parts.takeIf { all -> all.all { it.isNotBlank() && it.length <= MAX_ID } }?.joinToString(":")
    }

    override suspend fun translate(body: ByteArray): Resource<Unit> {
        val text = body.decodeToString()
        val kind = readOrNull(HookKind.serializer(), text) ?: return unreadable()
        // Verification events, and any Fonbnk adds, are acknowledged and ignored.
        if (kind.event != ORDER_CHANGED) return Resource.success(Unit)
        val order = orderIn(text)?.takeIf { it.id.isNotBlank() && it.id.length <= MAX_ID } ?: return unreadable()
        val listener =
            notifications() ?: return undelivered().also {
                log.warn("fonbnk webhook not delivered: nothing listens for payment partners")
            }
        return ring(listener, order)
    }

    /** A listener's exception stops here, thrown or as an error's cause, because the gateway logs causes. */
    private suspend fun ring(listener: PaymentPartnerNotifications, order: HookOrder): Resource<Unit> =
        try {
            val answer =
                listener.onOrderChanged(
                    partner = name,
                    network = Network.MAINNET,
                    partnerOrderId = order.id,
                    reference = order.merchantOrderParams?.takeIf { it.isNotBlank() && it.length <= MAX_ID },
                )
            if (answer is Resource.Error) Resource.error(answer.error) else answer
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("fonbnk webhook not delivered: error={}", e::class.simpleName)
            undelivered()
        }

    private fun orderIn(text: String): HookOrder? = readOrNull(OrderHook.serializer(), text)?.data?.order

    private fun undelivered(): Resource<Unit> =
        Resource.error(IntegrationError.Unavailable("Payment partner notifications"))

    private fun unreadable(): Resource<Unit> =
        Resource.error(IntegrationError.Rejected("The payment partner sent a notification that can't be read."))

    companion object {
        const val SIGNATURE_HEADER = "x-signature"
        private const val ORDER_CHANGED = "order-status-change"
        private const val MAX_ID = 64

        internal fun signatureOf(body: ByteArray, secret: String): String =
            sha256Hex(body + sha256Hex(secret.toByteArray()).toByteArray())

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

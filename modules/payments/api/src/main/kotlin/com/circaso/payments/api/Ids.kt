package com.circaso.payments.api

import com.circaso.shared.Uuid7
import com.circaso.shared.UuidIdSerializer
import kotlinx.serialization.Serializable
import java.util.UUID

/** One payout through a payment partner. Also the reference the partner echoes back, so an order can be found by it. */
@Serializable(with = PaymentOrderId.Serializer::class)
@JvmInline
value class PaymentOrderId(val value: UUID) {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): PaymentOrderId = PaymentOrderId(Uuid7.generate())

        fun parse(raw: String): PaymentOrderId? = Uuid7.parse(raw)?.let(::PaymentOrderId)
    }

    object Serializer : UuidIdSerializer<PaymentOrderId>("PaymentOrderId", ::PaymentOrderId, PaymentOrderId::value)
}

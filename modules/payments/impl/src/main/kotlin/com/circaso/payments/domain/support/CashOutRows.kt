package com.circaso.payments.domain.support

import com.circaso.identity.api.SignInEmail
import com.circaso.integrations.api.PaymentPartner
import com.circaso.payments.domain.models.CashOut
import com.circaso.payments.domain.models.CashOutPrice
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.payments.domain.repositories.ConsentRepository
import com.circaso.payments.domain.repositories.PriceRepository
import com.circaso.payments.domain.repositories.SettingsRepository

/** The rows an order is made from and written to. */
class CashOutRows(
    val prices: PriceRepository,
    val orders: CashOutRepository,
    val consents: ConsentRepository,
    val settings: SettingsRepository,
)

/** What a partner is about to be handed: everything was checked, nothing has been written yet. */
internal class PreparedCashOut(
    val order: CashOut,
    val price: CashOutPrice,
    val partner: PaymentPartner,
    val email: SignInEmail,
)

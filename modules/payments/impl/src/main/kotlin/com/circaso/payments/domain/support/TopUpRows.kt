package com.circaso.payments.domain.support

import com.circaso.identity.api.SignInEmail
import com.circaso.integrations.api.TopUpPartner
import com.circaso.payments.domain.models.TopUp
import com.circaso.payments.domain.models.TopUpPrice
import com.circaso.payments.domain.repositories.CashOutRepository
import com.circaso.payments.domain.repositories.SettingsRepository
import com.circaso.payments.domain.repositories.TopUpPriceRepository
import com.circaso.payments.domain.repositories.TopUpRepository

/** The rows a new top-up is made of, written in one transaction. */
class TopUpRows(
    val prices: TopUpPriceRepository,
    val orders: TopUpRepository,
    /** Both directions' open order is found here. */
    val cashOuts: CashOutRepository,
    val settings: SettingsRepository,
)

/** A new top-up every check has passed, before its row is written and the partner is asked. */
class TopUpPreparation(
    val order: TopUp,
    val price: TopUpPrice,
    val partner: TopUpPartner,
    val payer: TopUpPayer,
    val email: SignInEmail,
)

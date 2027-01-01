package com.circaso.payments.data.tables

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestamp

/** One network's switch and partners; edited by staff, version-checked. */
object SettingsTable : Table("payments.settings") {
    val network = text("network")
    val offRampState = text("off_ramp_state")
    val offRampPartners = text("off_ramp_partners")
    val ordersAllowed = integer("orders_allowed").default(0)
    val onRampState = text("on_ramp_state").default("OFF")
    val onRampPartners = text("on_ramp_partners").default("")
    val onRampOrdersAllowed = integer("on_ramp_orders_allowed").default(0)
    val updatedBy = text("updated_by").nullable()
    val updatedAt = timestamp("updated_at")
    val version = long("version").default(0)
    override val primaryKey = PrimaryKey(network)
}

/** Who may cash out while a network is in PREVIEW. */
object PreviewAccessTable : Table("payments.preview_access") {
    val userId = javaUUID("user_id")
    val network = text("network")
    val grantedBy = text("granted_by").nullable()
    val createdAt = timestamp("created_at")
    override val primaryKey = PrimaryKey(userId, network)
}

/** One row per request that must never be sent twice; the unique (order, kind, attempt) is the right to send it. */
object PartnerCallsTable : Table("payments.partner_calls") {
    val callId = javaUUID("call_id")
    val orderId = javaUUID("order_id")
    val kind = text("kind")
    val partner = text("partner")
    val network = text("network")
    val partnerOrderId = text("partner_order_id").nullable()
    val outcome = text("outcome")
    val reason = text("reason").nullable()
    val lookups = integer("lookups").default(0)
    val claimedAt = timestamp("claimed_at")
    val firstClaimedAt = timestamp("first_claimed_at")
    val settledAt = timestamp("settled_at").nullable()
    val attempt = integer("attempt").default(0)
    override val primaryKey = PrimaryKey(callId)

    init {
        uniqueIndex("partner_calls_once_key", orderId, kind, attempt)
    }
}

/** Prices given; `expires_at` is checked on use, and rows are purged long after it. */
object QuotesTable : Table("payments.quotes") {
    val quoteId = javaUUID("quote_id")
    val userId = javaUUID("user_id")
    val network = text("network")
    val partner = text("partner")
    val partnerQuoteId = text("partner_quote_id")
    val partnerExpiresAt = timestamp("partner_expires_at")
    val blockchain = text("blockchain")
    val tokenAddress = text("token_address")
    val destinationKind = text("destination_kind")
    val countryIso = text("country_iso")
    val operator = text("operator").nullable()
    val carrier = text("carrier").nullable()
    val askedSide = text("asked_side")
    val assetMinor = long("asset_minor")
    val fiatMinor = long("fiat_minor")
    val currency = text("currency")
    val fees = text("fees")
    val needs = text("needs")
    val validUntil = timestamp("valid_until")
    val createdAt = timestamp("created_at")
    val expiresAt = timestamp("expires_at")
    val direction = text("direction").default("CASH_OUT")
    val depositUsd = text("deposit_usd").nullable()
    val payoutUsd = text("payout_usd").nullable()
    override val primaryKey = PrimaryKey(quoteId)
}

/** One cash-out or top-up, told apart by its direction; the rules that must hold whatever the code does are its constraints. */
object OrdersTable : Table("payments.orders") {
    /** One incoming payment settles one top-up. */
    const val WALLET_DEPOSIT_KEY = "orders_wallet_deposit_key"

    val orderId = javaUUID("order_id")
    val quoteId = javaUUID("quote_id")
    val userId = javaUUID("user_id")
    val network = text("network")
    val partner = text("partner")
    val state = text("state")
    val failureReason = text("failure_reason").nullable()
    val holdsSlot = bool("holds_slot")
    val blockchain = text("blockchain")
    val tokenAddress = text("token_address")
    val assetMinor = long("asset_minor")
    val fiatMinor = long("fiat_minor")
    val currency = text("currency")
    val fees = text("fees")
    val destinationKind = text("destination_kind")
    val destinationMasked = text("destination_masked")
    val userAddress = text("user_address")
    val depositAddress = text("deposit_address").nullable()
    val payBy = timestamp("pay_by")
    val partnerOrderId = text("partner_order_id").nullable()
    val partnerStatus = text("partner_status").nullable()
    val partnerRawStatus = text("partner_raw_status").nullable()
    val partnerUpdatedAt = timestamp("partner_updated_at").nullable()
    val partnerMissingSince = timestamp("partner_missing_since").nullable()
    val partnerMissingAt = timestamp("partner_missing_at").nullable()
    val walletTransferId = javaUUID("wallet_transfer_id").nullable()
    val fundingTxHash = text("funding_tx_hash").nullable()
    val fundedAt = timestamp("funded_at").nullable()
    val payoutReference = text("payout_reference").nullable()
    val refundTxHash = text("refund_tx_hash").nullable()
    val nextCheckAt = timestamp("next_check_at").nullable()
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")
    val direction = text("direction").default("CASH_OUT")

    // A top-up's own.
    val stateSince = timestamp("state_since").nullable()
    val promptAttempts = integer("prompt_attempts").nullable()
    val promptMost = integer("prompt_most").nullable()
    val promptOpen = bool("prompt_open").nullable()
    val promptExecuted = bool("prompt_executed").nullable()
    val promptNextAt = timestamp("prompt_next_at").nullable()
    val promptTimeoutMs = long("prompt_timeout_ms").nullable()
    val promptedAt = timestamp("prompted_at").nullable()
    val noneWentAt = timestamp("none_went_at").nullable()
    val saidPaidAt = timestamp("said_paid_at").nullable()
    val remindedAt = timestamp("reminded_at").nullable()
    val moneySeenAt = timestamp("money_seen_at").nullable()
    val mpesaCode = text("mpesa_code").nullable()
    val payoutTxHash = text("payout_tx_hash").nullable()
    val walletDepositId = javaUUID("wallet_deposit_id").nullable()
    val walletDepositAt = timestamp("wallet_deposit_at").nullable()
    override val primaryKey = PrimaryKey(orderId)
}

/** An order's history: only ever added to. */
object OrderEventsTable : Table("payments.order_events") {
    val eventId = javaUUID("event_id")
    val orderId = javaUUID("order_id")
    val fromState = text("from_state").nullable()
    val toState = text("to_state")
    val partnerStatus = text("partner_status").nullable()
    val reason = text("reason").nullable()
    val movedBy = text("moved_by")
    val at = timestamp("at")
    override val primaryKey = PrimaryKey(eventId)
}

/** Who agreed to which wording of which partner, and when they first did. */
object ConsentsTable : Table("payments.consents") {
    val userId = javaUUID("user_id")
    val partner = text("partner")
    val version = text("version")
    val agreedAt = timestamp("agreed_at")
    override val primaryKey = PrimaryKey(userId, partner, version)
}

/** What `orders.direction` and `quotes.direction` say. */
internal object Directions {
    const val CASH_OUT = "CASH_OUT"
    const val TOP_UP = "TOP_UP"
}

/** Where a person stands with a partner's own identity check, as the partner last said. Deleted with the account. */
object PartnerKycTable : Table("payments.partner_kyc") {
    val userId = javaUUID("user_id")
    val partner = text("partner")
    val network = text("network")
    val state = text("state").nullable()
    val consentVersion = text("consent_version")
    val consentedAt = timestamp("consented_at")
    val checkedAt = timestamp("checked_at")
    val passedAt = timestamp("passed_at").nullable()
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")
    override val primaryKey = PrimaryKey(userId, partner, network)
}

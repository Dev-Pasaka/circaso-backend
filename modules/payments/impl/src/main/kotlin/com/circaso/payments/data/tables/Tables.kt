package com.circaso.payments.data.tables

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestamp

/** One network's switch and partners; edited by staff, version-checked. */
object SettingsTable : Table("payments.settings") {
    val network = text("network")
    val offRampState = text("off_ramp_state")
    val offRampPartners = text("off_ramp_partners")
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

/** One row per request that must never be sent twice; the unique (order, kind) is the right to send it. */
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
    override val primaryKey = PrimaryKey(callId)

    init {
        uniqueIndex("partner_calls_once_key", orderId, kind)
    }
}

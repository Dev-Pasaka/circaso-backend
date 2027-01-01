package com.circaso.ops.data.tables

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestamp

/** Who may sign in to the admin, with which role. One row per (lowercased) email. */
object StaffTable : Table("ops.staff") {
    val staffId = javaUUID("staff_id")
    val email = text("email")
    val role = text("role")
    val active = bool("active").default(true)
    val addedBy = text("added_by").nullable()
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")
    val version = long("version").default(0)
    override val primaryKey = PrimaryKey(staffId)

    init {
        uniqueIndex("staff_email_key", email)
    }
}

/** One line per staff action; see V1 for each column's meaning. */
object AuditLogTable : Table("ops.audit_log") {
    val entryId = javaUUID("entry_id")
    val actorId = javaUUID("actor_id")
    val actorEmail = text("actor_email")
    val actorRole = text("actor_role")
    val action = text("action")
    val targetType = text("target_type")
    val targetId = text("target_id").nullable()
    val reason = text("reason").nullable()
    val detail = text("detail").nullable()
    val outcome = text("outcome")
    val errorCode = text("error_code").nullable()
    val requestId = text("request_id").nullable()
    val at = timestamp("at")
    val finishedAt = timestamp("finished_at").nullable()
    override val primaryKey = PrimaryKey(entryId)

    init {
        index("audit_log_actor_idx", false, actorId, entryId)
        index("audit_log_action_idx", false, action, entryId)
        index("audit_log_target_idx", false, targetType, targetId, entryId)
    }
}

/** The provider's template id for each email; one row per template that has one. */
object EmailTemplatesTable : Table("ops.email_templates") {
    val template = text("template")
    val providerTemplateId = text("provider_template_id")
    val updatedBy = text("updated_by").nullable()
    val updatedAt = timestamp("updated_at")
    val version = long("version").default(1)
    override val primaryKey = PrimaryKey(template)
}

/** Decisions that take two ADMINs; see V3 for each column's meaning. */
object ApprovalsTable : Table("ops.approvals") {
    val approvalId = javaUUID("approval_id")
    val action = text("action")
    val targetType = text("target_type")
    val targetId = text("target_id")
    val environment = text("environment")
    val targetVersion = timestamp("target_version")
    val reason = text("reason")
    val requestedBy = javaUUID("requested_by")
    val requestedByEmail = text("requested_by_email")
    val requestedAt = timestamp("requested_at")
    val waitsUntil = timestamp("waits_until").nullable()
    val expiresAt = timestamp("expires_at")
    val state = text("state")
    val decidedBy = javaUUID("decided_by").nullable()
    val decidedByEmail = text("decided_by_email").nullable()
    val decidedAt = timestamp("decided_at").nullable()
    val decisionReason = text("decision_reason").nullable()
    val appliedAt = timestamp("applied_at").nullable()
    val errorCode = text("error_code").nullable()
    val announcedFrom = timestamp("announced_from").nullable()
    val adminsToldAt = timestamp("admins_told_at").nullable()
    val ownerToldAt = timestamp("owner_told_at").nullable()
    val noticeDueAt = timestamp("notice_due_at")
    override val primaryKey = PrimaryKey(approvalId)

    init {
        uniqueIndex("approvals_pending_key", action, targetId, environment) { state inList listOf("OPEN", "CONFIRMED") }
    }
}

/** The ADMINs an approval was announced to, so that nobody gets the email again because of somebody else's. */
object ApprovalNoticesTable : Table("ops.approval_notices") {
    val approvalId = javaUUID("approval_id").references(ApprovalsTable.approvalId)
    val staffId = javaUUID("staff_id")
    val announcedFrom = timestamp("announced_from")
    override val primaryKey = PrimaryKey(approvalId, staffId)
}

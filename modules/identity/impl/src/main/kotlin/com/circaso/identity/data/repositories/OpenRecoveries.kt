package com.circaso.identity.data.repositories

import com.circaso.identity.data.tables.ProviderLinksTable
import com.circaso.identity.data.tables.SupportRecoveriesTable
import com.circaso.identity.domain.models.RecoveryStatus
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.Query
import org.jetbrains.exposed.v1.r2dbc.select

/**
 * The accounts whose Google or Apple login an open support case (I15) would move to the recovered account. A case
 * stores the login and not who asked, so this goes through `provider_links`. Served by `support_recoveries_status_idx`
 * and the unique index on the login.
 */
internal fun openRecoveryRequesters(): Query =
    ProviderLinksTable
        .join(
            SupportRecoveriesTable,
            JoinType.INNER,
            additionalConstraint = {
                (SupportRecoveriesTable.newProvider eq ProviderLinksTable.provider) and
                    (SupportRecoveriesTable.newSubject eq ProviderLinksTable.subject)
            },
        ).select(ProviderLinksTable.userId)
        .where { SupportRecoveriesTable.status inList RecoveryStatus.OPEN.map { it.name } }

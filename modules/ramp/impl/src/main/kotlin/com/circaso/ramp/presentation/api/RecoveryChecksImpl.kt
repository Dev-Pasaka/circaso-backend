package com.circaso.ramp.presentation.api

import com.circaso.identity.api.RecoveryCheckLink
import com.circaso.identity.api.RecoveryCheckResult
import com.circaso.identity.api.RecoveryChecks
import com.circaso.ramp.presentation.services.RecoveryCheckService
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.util.UUID

/** identity:api's [RecoveryChecks]: the ramp stays the only one that asks the KYC provider anything. */
class RecoveryChecksImpl(private val service: RecoveryCheckService) : RecoveryChecks {
    override suspend fun canBeChecked(account: UserId): Boolean = service.canBeChecked(account)

    override suspend fun start(caseId: UUID, account: UserId): Resource<RecoveryCheckLink> =
        service.start(caseId, account)

    override suspend fun result(caseId: UUID): RecoveryCheckResult? = service.result(caseId)

    override suspend fun stillMatches(caseId: UUID): Boolean = service.stillMatches(caseId)
}

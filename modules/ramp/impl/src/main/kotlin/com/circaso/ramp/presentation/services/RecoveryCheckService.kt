package com.circaso.ramp.presentation.services

import com.circaso.identity.api.RecoveryCheckLink
import com.circaso.identity.api.RecoveryCheckResult
import com.circaso.ramp.domain.usecases.CanCheckRecovery
import com.circaso.ramp.domain.usecases.ConfirmRecoveryMatch
import com.circaso.ramp.domain.usecases.GetRecoveryResult
import com.circaso.ramp.domain.usecases.StartRecoveryCheck
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.util.UUID

/** What identity asks the ramp about a recovery case. */
class RecoveryCheckService(
    private val canCheckRecovery: CanCheckRecovery,
    private val startRecoveryCheck: StartRecoveryCheck,
    private val getRecoveryResult: GetRecoveryResult,
    private val confirmRecoveryMatch: ConfirmRecoveryMatch,
) {
    suspend fun canBeChecked(account: UserId): Boolean = canCheckRecovery(account)

    suspend fun start(caseId: UUID, account: UserId): Resource<RecoveryCheckLink> = startRecoveryCheck(caseId, account)

    suspend fun result(caseId: UUID): RecoveryCheckResult? = getRecoveryResult(caseId)

    suspend fun stillMatches(caseId: UUID): Boolean = confirmRecoveryMatch(caseId)
}

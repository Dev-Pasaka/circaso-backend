package com.circaso.ramp.domain.repositories

import com.circaso.ramp.domain.models.PersonClearance
import com.circaso.shared.UserId

/** `ramp.person_clearances`: what staff cleared for one approval of one person. */
interface PersonClearanceRepository {
    /** The newest one for that approval, or null. */
    suspend fun latest(userId: UserId, sessionId: String): PersonClearance?

    suspend fun add(clearance: PersonClearance)
}

package com.circaso.payments.data.support

import com.circaso.infrastructure.api.Database
import java.time.Duration

/** `payments.purge-expired`: deletes old prices and keeps the outbox's daily partitions rolling. */
class PaymentsExpiry(private val database: Database) {
    suspend fun run(): Int =
        database.purgeExpired("quotes") + database.maintainDailyPartitions("outbox", RETENTION).count

    private companion object {
        val RETENTION: Duration = Duration.ofDays(7)
    }
}

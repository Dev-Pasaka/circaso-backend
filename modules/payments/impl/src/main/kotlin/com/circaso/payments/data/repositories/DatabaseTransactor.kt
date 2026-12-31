package com.circaso.payments.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.payments.domain.ports.Transactor

/** The domain's transaction boundary over payments' [Database]: repositories called inside it join the transaction. */
class DatabaseTransactor(private val database: Database) : Transactor {
    override suspend fun <T> run(operation: String, block: suspend () -> T): T = database.tx(operation) { block() }
}

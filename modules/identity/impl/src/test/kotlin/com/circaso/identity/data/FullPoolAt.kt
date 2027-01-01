package com.circaso.identity.data

import com.circaso.infrastructure.api.Database
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import java.util.concurrent.atomic.AtomicInteger

/**
 * The real [inner] database, except that every connection of the app pool is taken while [operation] asks for one, so
 * it waits out the pool's own acquire timeout. [failure] is what it then met.
 */
class FullPoolAt(private val operation: String, private val inner: Database) : Database by inner {
    var failure: Throwable? = null
        private set

    override suspend fun <T> tx(
        operation: String,
        durable: Boolean,
        block: suspend R2dbcTransaction.() -> T,
    ): T {
        if (operation != this.operation) return inner.tx("test.pass", durable, block)
        return coroutineScope {
            val held = AtomicInteger()
            val release = CompletableDeferred<Unit>()
            repeat(APP_POOL_SIZE) {
                launch {
                    inner.tx("test.hold") {
                        exec("SELECT 1") // the first statement is what borrows the connection
                        held.incrementAndGet()
                        release.await()
                    }
                }
            }
            withTimeout(HOLD_WITHIN_MS) { while (held.get() < APP_POOL_SIZE) delay(5) }
            try {
                inner.tx("test.starved", durable, block)
            } catch (e: Exception) {
                failure = e
                throw e
            } finally {
                release.complete(Unit)
            }
        }
    }

    private companion object {
        /** `database.pool.app-size`'s default, which the test pools use. */
        const val APP_POOL_SIZE = 10
        const val HOLD_WITHIN_MS = 5_000L
    }
}

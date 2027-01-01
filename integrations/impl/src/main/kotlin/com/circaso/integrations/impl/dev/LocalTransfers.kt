package com.circaso.integrations.impl.dev

import com.circaso.integrations.api.AssetBalance
import com.circaso.integrations.api.CustodyDirection
import com.circaso.integrations.api.CustodyNotifications
import com.circaso.integrations.api.CustodyTransaction
import com.circaso.integrations.api.CustodyTransactionState
import com.circaso.integrations.api.TransferRequest
import com.circaso.shared.Asset
import com.circaso.shared.Network
import com.circaso.shared.WalletNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * What a phone and a chain would do for [LogCustody] on a developer's machine, where there is neither: every wallet
 * always holds 1 000 USDC, and a prepared payment counts as signed and is confirmed after [settledAfter], with a made
 * up hash. So a sale goes from its order to its payout by itself. Only where `INTEGRATIONS_CUSTODY_LOG_PAYS` asks for
 * it, on testnet, with `CIRCASO_ENV` set to `local`. `INTEGRATIONS_CUSTODY_LOG_PAYS_AFTER_SECONDS` is [settledAfter]:
 * nobody can sign or cancel there, so a long one is how an order that still waits is tried in the app.
 */
class LocalTransfers(
    private val clock: Clock = Clock.systemUTC(),
    private val settledAfter: Duration,
    private val notifications: () -> CustodyNotifications? = { null },
) {
    private val log = LoggerFactory.getLogger(LocalTransfers::class.java)
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun funded(balances: List<AssetBalance>): List<AssetBalance> =
        balances.map { if (it.asset.symbol == Asset.USDC.symbol) it.copy(amountMinor = ENDLESS) else it }

    fun prepared(
        custody: FakeCustody,
        circleUserId: String,
        request: TransferRequest,
    ) {
        background.launch { settle(custody, circleUserId, request) }
    }

    /** Kept with the custody's transactions first, so the wallet's own reconciling finds it if nobody is listening. */
    private suspend fun settle(
        custody: FakeCustody,
        circleUserId: String,
        request: TransferRequest,
    ) {
        delay(settledAfter.toMillis())
        val confirmed = confirmed(custody, circleUserId, request)
        custody.transactions[confirmed.circleTxId] = confirmed
        try {
            withContext(WalletNetwork(Network.TESTNET)) { notifications()?.onTransaction(confirmed) }
            log.info("custody (log): transfer ref {} reported as confirmed", request.refId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("custody (log): the transfer's doorbell failed: error={}", e::class.simpleName)
        }
    }

    private fun confirmed(
        custody: FakeCustody,
        circleUserId: String,
        request: TransferRequest,
    ) = CustodyTransaction(
        circleTxId = "log-${request.refId}",
        circleUserId = circleUserId,
        walletId = request.walletId,
        blockchain = request.blockchain,
        direction = CustodyDirection.OUT,
        state = CustodyTransactionState.CONFIRMED,
        amount = request.amount,
        sourceAddress =
            custody.wallets[circleUserId]
                .orEmpty()
                .firstOrNull { it.walletId == request.walletId }
                ?.address
                .orEmpty(),
        destinationAddress = request.destinationAddress,
        refId = request.refId,
        txHash = "0x" + (hex(request.refId) + hex("${request.refId}-2")),
        failureReason = "",
        updatedAt = clock.instant(),
        tokenAddress = request.tokenAddress,
    )

    private fun hex(seed: String): String = UUID.nameUUIDFromBytes(seed.toByteArray()).toString().replace("-", "")

    private companion object {
        val ENDLESS: BigInteger = BigInteger.valueOf(1_000_000_000)
    }
}

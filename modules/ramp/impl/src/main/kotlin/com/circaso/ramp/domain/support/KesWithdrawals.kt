package com.circaso.ramp.domain.support

import com.circaso.integrations.api.CollectionCredentials
import com.circaso.integrations.api.CollectionProviders
import com.circaso.integrations.api.MobileCollections
import com.circaso.integrations.api.PayoutLookup
import com.circaso.integrations.api.PayoutRejection
import com.circaso.integrations.api.PayoutRequest
import com.circaso.integrations.api.PayoutResult
import com.circaso.integrations.api.PayoutStatus
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.domain.errors.RampError
import com.circaso.ramp.domain.models.AlertKind
import com.circaso.ramp.domain.models.KesWithdrawCommand
import com.circaso.ramp.domain.models.KesWithdrawal
import com.circaso.ramp.domain.models.KesWithdrawalFailure
import com.circaso.ramp.domain.models.KesWithdrawalPage
import com.circaso.ramp.domain.models.KesWithdrawalState
import com.circaso.ramp.domain.models.Merchant
import com.circaso.ramp.domain.models.MerchantState
import com.circaso.ramp.domain.models.PasskeyAssertion
import com.circaso.ramp.domain.models.PayoutNumber
import com.circaso.ramp.domain.models.PayoutNumberBook
import com.circaso.ramp.domain.models.PayoutNumberCommand
import com.circaso.ramp.domain.models.RampSettings
import com.circaso.ramp.domain.models.StepUpBinding
import com.circaso.ramp.domain.models.UnlockedKeys
import com.circaso.ramp.domain.ports.PayoutJournal
import com.circaso.ramp.domain.ports.RampAlerts
import com.circaso.ramp.domain.ports.TradingSessions
import com.circaso.ramp.domain.ports.Transactor
import com.circaso.ramp.domain.repositories.CredentialRepository
import com.circaso.ramp.domain.repositories.KesWithdrawalRepository
import com.circaso.ramp.domain.repositories.MerchantRepository
import com.circaso.ramp.domain.repositories.MerchantSecurityRepository
import com.circaso.ramp.domain.repositories.PayoutHoldRepository
import com.circaso.ramp.domain.repositories.PayoutNumberRepository
import com.circaso.shared.FiatAmount
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.Uuid7
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Kenyan mobile numbers as a merchant types them (`07…`, `01…`, `254…`, `+254…`), to E.164; null for anything else. */
object KenyanMobiles {
    private val SEPARATORS = Regex("[\\s\\-().]")
    private val NATIONAL = Regex("^[71][0-9]{8}$")

    fun parse(raw: String): PhoneNumber? {
        val typed = raw.replace(SEPARATORS, "")
        val national =
            when {
                typed.startsWith("+254") -> typed.removePrefix("+254")
                typed.startsWith("254") -> typed.removePrefix("254")
                typed.startsWith("0") -> typed.removePrefix("0")
                else -> return null
            }
        if (!NATIONAL.matches(national)) return null
        return PhoneNumber.parse("+254$national")
    }
}

/**
 * A merchant taking shillings out of their **FinoQ payment wallet** to an M-Pesa number of their own (2026-12-30, RM22
 * and RM23). The owner: merchants could withdraw their USDC but not what they topped up; "after all, it's their own
 * money". Decided with the owner: the payment wallet only (the only wallet with a documented way out: the payout sales
 * already use), to saved M-Pesa numbers only.
 *
 * **Numbers first, with the cooling-off delay** of USDC addresses (`withdraw_destination_delay_hours`, stored on the
 * row), saved and removed with the PIN and, once the merchant has a passkey, its confirmation ([StepUp]); each change
 * emails them. No exception for the contact phone: RM1 changes it without the PIN.
 *
 * **Sent in the request, once.** The PIN opens the merchant's sealed account (so it is always checked), and this node
 * holds the keys without putting them online ([TradingSessions.hold]) while the withdrawal is open. Under the
 * merchant's row lock (the lock a sale's hold takes), the amount and the payout's published fee must fit the payment
 * wallet read live less what open sales and withdrawals hold; a `payout_holds` row keeps them from being promised to
 * a sale. The row is written `SENDING` before the payout is asked for and never sent again; only the provider's
 * lookup says it was paid ([lookUp]). Nothing settled within [WINDOW]: `UNRESOLVED`, the hold released (the live
 * balance is the truth from then on) and staff told; a later "paid" still records it.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class KesWithdrawals(
    private val merchants: MerchantRepository,
    private val credentials: CredentialRepository,
    private val pins: PinGuard,
    private val sessions: TradingSessions,
    private val providers: CollectionProviders,
    private val balances: ProviderBalancesReader,
    private val fees: PayoutFees,
    private val settings: SettingsBook,
    private val numbers: PayoutNumberRepository,
    private val withdrawals: KesWithdrawalRepository,
    private val holds: PayoutHoldRepository,
    private val transactor: Transactor,
    private val clock: Clock,
    private val stepUp: StepUp,
    private val security: MerchantSecurityRepository,
    private val alerts: MerchantAlerts,
    private val rampAlerts: RampAlerts,
    private val journal: PayoutJournal,
) {
    // ---- numbers (RM22) ----

    suspend fun book(merchantId: MerchantId, network: Network): PayoutNumberBook =
        PayoutNumberBook(
            numbers = numbers.live(merchantId),
            // Saved M-Pesa numbers have no cooling-off (decided 2026-12-30): usable as soon as they are saved.
            delayHours = 0,
            max = MAX_NUMBERS,
            now = clock.instant(),
        )

    suspend fun addNumber(
        merchantId: MerchantId,
        network: Network,
        command: PayoutNumberCommand,
    ): Resource<PayoutNumber> {
        approved(merchantId)?.let { return it }
        if (security.find(merchantId).locked) return Resource.error(RampError.WithdrawalsLocked)
        if (stepUp.blockedWithoutPasskey(merchantId)) return Resource.error(RampError.PasskeyRequired)
        val phone = KenyanMobiles.parse(command.phone) ?: return Resource.error(RampError.PhoneInvalid)
        val live = numbers.live(merchantId)
        if (live.any { it.phone == phone }) return Resource.error(RampError.PayoutNumberExists)
        if (live.size >= MAX_NUMBERS) return Resource.error(RampError.PayoutNumbersFull(MAX_NUMBERS))
        checkPin(merchantId, command.pin)?.let { return it }
        stepUp.check(StepUpBinding.addPayoutNumber(merchantId, phone.e164, command.label), command.passkey)?.let {
            return it
        }
        val now = clock.instant()
        val number =
            PayoutNumber(
                numberId = Uuid7.generate(now),
                merchantId = merchantId,
                phone = phone,
                label = command.label.trim(),
                createdAt = now,
                usableAt = now,
            )
        val inserted =
            transactor.run("payout-numbers.add") {
                numbers.insert(number).also { if (it) alerts.payoutNumberAdded(number, now) }
            }
        return if (inserted) Resource.success(number) else Resource.error(RampError.PayoutNumberExists)
    }

    suspend fun removeNumber(
        merchantId: MerchantId,
        numberId: UUID,
        pin: String,
        passkey: PasskeyAssertion? = null,
    ): Resource<Unit> {
        val number =
            numbers.find(numberId)?.takeIf { it.merchantId == merchantId && it.removedAt == null }
                ?: return Resource.error(RampError.PayoutNumberNotFound)
        checkPin(merchantId, pin)?.let { return it }
        stepUp.check(StepUpBinding.removePayoutNumber(merchantId, numberId), passkey)?.let { return it }
        val now = clock.instant()
        // Nothing to cancel: a withdrawal is sent in its own request, so none waits on a number.
        transactor.run("payout-numbers.remove") {
            if (numbers.remove(numberId, now)) alerts.payoutNumberRemoved(number, now)
        }
        return Resource.success(Unit)
    }

    // ---- withdrawals (RM23) ----

    @Suppress("ReturnCount", "CyclomaticComplexMethod", "LongMethod")
    suspend fun withdraw(
        merchantId: MerchantId,
        network: Network,
        command: KesWithdrawCommand,
    ): Resource<KesWithdrawal> {
        val merchant =
            when (val ready = readyMerchant(merchantId)) {
                is Resource.Error -> return ready
                is Resource.Success -> ready.data
            }
        val accountId = merchant.payoutAccountId ?: return Resource.error(RampError.TopUpAccountMissing)
        val callbackKey = merchant.callbackKey ?: return Resource.error(RampError.MerchantSetupIncomplete)
        if (security.find(merchantId).locked) return Resource.error(RampError.WithdrawalsLocked)
        if (stepUp.blockedWithoutPasskey(merchantId)) return Resource.error(RampError.PasskeyRequired)
        amountProblem(command.amountMinor)?.let { return Resource.error(it) }
        val now = clock.instant()
        val number =
            numbers.find(command.numberId)?.takeIf { it.merchantId == merchantId && it.removedAt == null }
                ?: return Resource.error(RampError.PayoutNumberNotFound)
        if (!number.isUsableAt(now)) return Resource.error(RampError.PayoutNumberNotReady(number.usableAt.toString()))
        val keys =
            when (val unlocked = unlock(merchantId, command.pin)) {
                is Resource.Error -> return unlocked
                is Resource.Success -> unlocked.data
            }
        // A repeat of the same request (its Idempotency-Key) is the same withdrawal: nothing new to confirm or send.
        command.idempotencyKey?.let { key -> withdrawals.byKey(merchantId, key)?.let { return Resource.success(it) } }
        if (withdrawals.open(merchantId) != null) return Resource.error(RampError.KesWithdrawalInProgress)
        stepUp
            .check(
                StepUpBinding.withdrawKes(merchantId, number.numberId, command.amountMinor),
                command.passkey,
            )?.let {
                return it
            }
        val collections = providers.named(keys.provider) ?: return Resource.error(RampError.CollectionsUnavailable)

        // The provider is read outside the transaction, which holds database work only.
        val balance =
            balances.read(merchant)?.finoqPayment?.minor ?: return Resource.error(RampError.BalanceUnavailable)
        val current = settings.of(network)
        val fee = fees.of(current.copy(collectionsProvider = keys.provider), command.amountMinor)
        val withdrawal =
            KesWithdrawal(
                withdrawalId = Uuid7.generate(now),
                merchantId = merchantId,
                network = network,
                provider = keys.provider,
                numberId = number.numberId,
                phone = number.phone,
                label = number.label,
                amountMinor = command.amountMinor,
                fee = fee,
                state = KesWithdrawalState.SENDING,
                outcome = SENDING,
                idempotencyKey = command.idempotencyKey,
                createdAt = now,
                updatedAt = now,
            )
        val dayStart = Periods.merchantDay(now).atStartOfDay().toInstant(Periods.MERCHANT_ZONE)
        val written =
            transactor.attempt("kes-withdrawals.request") {
                merchants.lock(merchantId) ?: return@attempt Resource.error(RampError.MerchantNotFound)
                // Under the merchant's row lock, which a lock takes too: none is written after one.
                if (security.find(merchantId).locked) return@attempt Resource.error(RampError.WithdrawalsLocked)
                val feeMinor = fee?.feeMinor ?: 0
                val free = (balance - holds.openTotal(merchantId)).coerceAtLeast(0)
                val left = DAILY_MAX_MINOR - withdrawals.totalSince(merchantId, dayStart)
                when {
                    withdrawal.holdMinor > free -> {
                        val most = wholeShillings((free - feeMinor).coerceAtLeast(0))
                        Resource.error(RampError.InsufficientBalance(most, AlertText.kes(most)))
                    }

                    command.amountMinor > left -> {
                        val shown = left.coerceAtLeast(0)
                        Resource.error(RampError.KesLimitExceeded(shown, AlertText.kes(shown)))
                    }

                    !withdrawals.insert(withdrawal) -> {
                        Resource.success(null)
                    }

                    else -> {
                        holds.holdWithdrawal(withdrawal.withdrawalId, merchantId, withdrawal.holdMinor, now)
                        alerts.kesWithdrawal(AlertKind.KES_WITHDRAWAL_REQUESTED, withdrawal, now)
                        Resource.success(withdrawal)
                    }
                }
            }
        val saved =
            when (written) {
                is Resource.Error -> return written
                is Resource.Success -> written.data ?: return repeated(merchantId, command)
            }
        val request =
            PayoutRequest(
                payee = saved.phone,
                amount = FiatAmount(saved.amountMinor, RampSettings.FIAT),
                reference = saved.withdrawalId.toString(),
                callbackUrl = Callbacks.url(current.callbackBaseUrl, callbackKey),
                accountId = accountId,
            )
        val result = send(collections, keys.credentials, request)
        journal.step("kes withdrawal sent", "${saved.withdrawalId} merchant=$merchantId", said(result))
        return Resource.success(sent(saved, result))
    }

    /** The insert met the merchant's open withdrawal or the same key: the one with the key is the answer. */
    private suspend fun repeated(merchantId: MerchantId, command: KesWithdrawCommand): Resource<KesWithdrawal> =
        command.idempotencyKey
            ?.let { withdrawals.byKey(merchantId, it) }
            ?.let { Resource.success(it) }
            ?: Resource.error(RampError.KesWithdrawalInProgress)

    suspend fun page(merchantId: MerchantId, limit: Int): KesWithdrawalPage {
        val now = clock.instant()
        val dayStart = Periods.merchantDay(now).atStartOfDay().toInstant(Periods.MERCHANT_ZONE)
        return KesWithdrawalPage(
            withdrawals = withdrawals.recent(merchantId, limit.coerceIn(1, MAX_PAGE)),
            minMinor = MIN_MINOR,
            maxMinor = MAX_MINOR,
            dailyMaxMinor = DAILY_MAX_MINOR,
            usedTodayMinor = withdrawals.totalSince(merchantId, dayStart),
        )
    }

    /**
     * One of the merchant's withdrawals; one still open, or `UNRESOLVED` (a late "paid" still records it), is asked
     * about first, at most every [ASK_EVERY].
     */
    suspend fun view(merchantId: MerchantId, withdrawalId: UUID): Resource<KesWithdrawal> {
        val withdrawal =
            withdrawals.find(withdrawalId)?.takeIf { it.merchantId == merchantId }
                ?: return Resource.error(RampError.KesWithdrawalNotFound)
        val asked = withdrawal.state.isOpen || withdrawal.state == KesWithdrawalState.UNRESOLVED
        if (!asked || withdrawal.updatedAt.plus(ASK_EVERY).isAfter(clock.instant())) {
            return Resource.success(withdrawal)
        }
        return Resource.success(lookUp(withdrawal))
    }

    /** The provider's callback named [reference] on [merchantId]'s address: if it is one of their withdrawals, asked. */
    suspend fun rung(merchantId: MerchantId, reference: String) {
        val withdrawalId = runCatching { UUID.fromString(reference.trim()) }.getOrNull() ?: return
        val withdrawal = withdrawals.find(withdrawalId)?.takeIf { it.merchantId == merchantId } ?: return
        lookUp(withdrawal)
    }

    /** Open withdrawals nobody asked about lately, looked up (the job: no callback, nobody watching the portal). */
    suspend fun sweep(): Int {
        val due = withdrawals.stale(clock.instant().minus(SWEEP_AFTER), LIMIT)
        due.forEach { lookUp(it) }
        return due.size
    }

    /** Whether the merchant's keys are still needed on this node: an open withdrawal is still being looked up. */
    suspend fun needsKeys(merchantId: MerchantId): Boolean = withdrawals.open(merchantId) != null

    /**
     * Asks the provider what became of [withdrawal] and records it. One still `SENDING` is asked about only once its
     * call can't still be running; one `UNRESOLVED` is moved only by the provider's "paid".
     */
    @Suppress("ReturnCount")
    suspend fun lookUp(withdrawal: KesWithdrawal): KesWithdrawal {
        val late = withdrawal.state == KesWithdrawalState.UNRESOLVED
        if (!withdrawal.state.isOpen && !late) return withdrawal
        val now = clock.instant()
        if (withdrawal.state == KesWithdrawalState.SENDING &&
            withdrawal.updatedAt
                .plus(SalePayouts.SENDING_STALE)
                .isAfter(now)
        ) {
            return withdrawal
        }
        val keys = sessions.of(withdrawal.merchantId)?.takeIf { it.provider == withdrawal.provider }
        val collections = keys?.let { providers.named(it.provider) }
        if (keys == null || collections == null) {
            return if (late) withdrawal else expireIfDue(withdrawal.copy(outcome = "no_keys"), now)
        }
        val status = ask(collections, keys.credentials, withdrawal)
        journal.step("kes withdrawal looked up", withdrawal.withdrawalId.toString(), SalePayouts.said(status))
        if (status is PayoutStatus.Paid) return paid(withdrawal, status, now)
        if (late) return withdrawal
        return when (status) {
            is PayoutStatus.Failed -> {
                close(withdrawal, KesWithdrawalState.FAILED, KesWithdrawalFailure.FAILED, "failed:${status.reason}")
            }

            else -> {
                expireIfDue(withdrawal.copy(outcome = "looked_up:${SalePayouts.said(status)}"), now)
            }
        }
    }

    private suspend fun paid(
        withdrawal: KesWithdrawal,
        status: PayoutStatus.Paid,
        now: Instant,
    ): KesWithdrawal {
        val paidMinor = status.amount?.amountMinor
        val outcome = if (paidMinor == null || paidMinor == withdrawal.amountMinor) "paid" else "paid:amount_mismatch"
        if (outcome != "paid") rampAlerts.stuck("kes withdrawal ${withdrawal.withdrawalId}", outcome)
        // Read again: it refreshes what RM2 shows.
        merchants.find(withdrawal.merchantId)?.let { balances.read(it) }
        val after =
            withdrawal.copy(
                state = KesWithdrawalState.PAID,
                failure = null,
                outcome = outcome,
                receipt = status.providerReceipt ?: withdrawal.receipt,
                updatedAt = now,
                closedAt = now,
            )
        return record(withdrawal, after)
    }

    private suspend fun sent(withdrawal: KesWithdrawal, result: PayoutResult): KesWithdrawal {
        val now = clock.instant()
        val recorded =
            when (result) {
                is PayoutResult.Accepted -> {
                    record(
                        withdrawal,
                        withdrawal.copy(
                            state = KesWithdrawalState.ACCEPTED,
                            outcome = "accepted",
                            providerReference = result.receipt.providerReference,
                            secondaryReference = result.receipt.secondaryReference,
                            updatedAt = now,
                        ),
                    )
                }

                PayoutResult.Unknown -> {
                    record(
                        withdrawal,
                        withdrawal.copy(state = KesWithdrawalState.UNKNOWN, outcome = "unknown", updatedAt = now),
                    )
                }

                is PayoutResult.Rejected -> {
                    val cost = result.cost?.let { ":cost=${it.amountMinor}" }.orEmpty()
                    close(
                        withdrawal,
                        KesWithdrawalState.NOT_SENT,
                        failureOf(result.reason),
                        "rejected:${result.reason.name}$cost",
                    )
                }

                PayoutResult.InsufficientBalance -> {
                    close(
                        withdrawal,
                        KesWithdrawalState.NOT_SENT,
                        KesWithdrawalFailure.INSUFFICIENT_BALANCE,
                        "insufficient_balance",
                    )
                }

                PayoutResult.Unavailable -> {
                    close(
                        withdrawal,
                        KesWithdrawalState.NOT_SENT,
                        KesWithdrawalFailure.PROVIDER_UNAVAILABLE,
                        "unavailable",
                    )
                }
            }
        // An unclear answer is looked up at once (by our reference), never sent again.
        return if (recorded.state == KesWithdrawalState.UNKNOWN) lookUp(recorded) else recorded
    }

    private suspend fun close(
        withdrawal: KesWithdrawal,
        state: KesWithdrawalState,
        failure: KesWithdrawalFailure?,
        outcome: String,
    ): KesWithdrawal {
        val now = clock.instant()
        return record(
            withdrawal,
            withdrawal.copy(state = state, failure = failure, outcome = outcome, updatedAt = now, closedAt = now),
        )
    }

    /** Still inside [WINDOW]: only touched, so the sweep asks again later. Past it: `UNRESOLVED`, staff told. */
    private suspend fun expireIfDue(withdrawal: KesWithdrawal, now: Instant): KesWithdrawal {
        if (withdrawal.createdAt.plus(WINDOW).isAfter(now)) return record(withdrawal, withdrawal.copy(updatedAt = now))
        journal.step("kes withdrawal unresolved", withdrawal.withdrawalId.toString(), withdrawal.outcome.orEmpty())
        rampAlerts.stuck("kes withdrawal ${withdrawal.withdrawalId}", "unresolved")
        return record(
            withdrawal,
            withdrawal.copy(state = KesWithdrawalState.UNRESOLVED, updatedAt = now, closedAt = now),
        )
    }

    /**
     * Moves the row from the state it was read in, and with it (in one transaction) the hold and the merchant's email.
     * Another caller that moved it first wins, and is what we answer.
     */
    private suspend fun record(before: KesWithdrawal, after: KesWithdrawal): KesWithdrawal {
        val now = clock.instant()
        val moved =
            transactor.run("kes-withdrawals.move") {
                withdrawals.move(after, setOf(before.state)).also { moved ->
                    if (moved && after.state != before.state) settled(before, after, now)
                }
            }
        return if (moved) after else withdrawals.find(before.withdrawalId) ?: before
    }

    private suspend fun settled(
        before: KesWithdrawal,
        after: KesWithdrawal,
        now: Instant,
    ) {
        when (after.state) {
            KesWithdrawalState.PAID -> {
                holds.closeWithdrawal(after.withdrawalId, consumed = true, at = now)
                alerts.kesWithdrawal(AlertKind.KES_WITHDRAWAL_PAID, after, now)
            }

            KesWithdrawalState.FAILED, KesWithdrawalState.NOT_SENT, KesWithdrawalState.UNRESOLVED -> {
                holds.closeWithdrawal(after.withdrawalId, consumed = false, at = now)
                if (before.state.isOpen) alerts.kesWithdrawal(AlertKind.KES_WITHDRAWAL_FAILED, after, now)
            }

            KesWithdrawalState.SENDING, KesWithdrawalState.ACCEPTED, KesWithdrawalState.UNKNOWN -> {
                Unit
            }
        }
    }

    private suspend fun ask(
        collections: MobileCollections,
        keys: CollectionCredentials,
        withdrawal: KesWithdrawal,
    ): PayoutStatus =
        try {
            collections.lookUpPayout(
                keys,
                PayoutLookup(withdrawal.withdrawalId.toString(), withdrawal.providerReference),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PayoutStatus.Unknown
        }

    /** A call that was cancelled or threw is `Unknown`: the request may have left. */
    private suspend fun send(
        collections: MobileCollections,
        keys: CollectionCredentials,
        request: PayoutRequest,
    ): PayoutResult =
        try {
            collections.sendPayout(keys, request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            journal.step("kes withdrawal call failed", request.reference, e::class.simpleName.orEmpty())
            PayoutResult.Unknown
        }

    /** The PIN opens the merchant's sealed account; this node then holds the keys, without putting them online. */
    private suspend fun unlock(merchantId: MerchantId, pin: String): Resource<UnlockedKeys> {
        val sealed = credentials.find(merchantId) ?: return Resource.error(RampError.MerchantSetupIncomplete)
        return when (val opened = pins.open(merchantId, sealed, pin)) {
            is Resource.Error -> {
                opened
            }

            is Resource.Success -> {
                sessions.hold(merchantId, UnlockedKeys(sealed.provider, opened.data))
                Resource.success(sessions.of(merchantId) ?: UnlockedKeys(sealed.provider, opened.data))
            }
        }
    }

    private suspend fun checkPin(merchantId: MerchantId, pin: String): Resource.Error? {
        val sealed = credentials.find(merchantId) ?: return Resource.Error(RampError.MerchantSetupIncomplete)
        return pins.open(merchantId, sealed, pin) as? Resource.Error
    }

    private suspend fun readyMerchant(merchantId: MerchantId): Resource<Merchant> {
        val merchant = merchants.find(merchantId) ?: return Resource.error(RampError.MerchantNotFound)
        if (merchant.state != MerchantState.APPROVED) return Resource.error(RampError.MerchantNotApproved)
        return Resource.success(merchant)
    }

    private suspend fun approved(merchantId: MerchantId): Resource.Error? = readyMerchant(merchantId) as? Resource.Error

    private fun failureOf(reason: PayoutRejection): KesWithdrawalFailure =
        when (reason) {
            PayoutRejection.AMOUNT_BELOW_COST -> {
                KesWithdrawalFailure.BELOW_COST
            }

            PayoutRejection.CREDENTIALS_REFUSED -> {
                KesWithdrawalFailure.CREDENTIALS_REFUSED
            }

            PayoutRejection.INVALID_REQUEST, PayoutRejection.NOT_SUPPORTED, PayoutRejection.REFUSED -> {
                KesWithdrawalFailure.REFUSED
            }
        }

    private fun said(result: PayoutResult): String =
        when (result) {
            is PayoutResult.Rejected -> "Rejected:${result.reason.name}"
            else -> result::class.simpleName.orEmpty()
        }

    companion object {
        /** KES 10 to KES 150,000 a withdrawal and KES 300,000 a Nairobi day, whole shillings. */
        // TODO(decision: move the KES withdrawal limits into ramp.settings, editable in RO5)
        const val MIN_SHILLINGS = 10L
        const val MAX_SHILLINGS = 150_000L
        const val DAILY_MAX_SHILLINGS = 300_000L
        const val MIN_MINOR = MIN_SHILLINGS * FiatAmount.MINOR_PER_UNIT
        const val MAX_MINOR = MAX_SHILLINGS * FiatAmount.MINOR_PER_UNIT
        const val DAILY_MAX_MINOR = DAILY_MAX_SHILLINGS * FiatAmount.MINOR_PER_UNIT
        const val MAX_NUMBERS = 5

        /** Nothing settled it in this long: `UNRESOLVED`. */
        val WINDOW: Duration = Duration.ofMinutes(30)
        val ASK_EVERY: Duration = Duration.ofSeconds(3)
        private val SWEEP_AFTER: Duration = Duration.ofSeconds(10)
        private const val LIMIT = 50
        private const val MAX_PAGE = 100
        private const val SENDING = "sending"

        /** The amount's problem, in the words RM23 answers; null when it is fine. */
        fun amountProblem(amountMinor: Long): RampError? =
            when {
                amountMinor % FiatAmount.MINOR_PER_UNIT != 0L -> {
                    RampError.KesAmountInvalid("Withdraw whole shillings.", "whole shillings")
                }

                amountMinor < MIN_MINOR -> {
                    RampError.KesAmountInvalid("Withdraw at least KES $MIN_SHILLINGS.", "at least $MIN_MINOR")
                }

                amountMinor > MAX_MINOR -> {
                    RampError.KesAmountInvalid(
                        "Withdraw at most KES ${"%,d".format(MAX_SHILLINGS)} at a time.",
                        "at most $MAX_MINOR",
                    )
                }

                else -> {
                    null
                }
            }

        /** Down to whole shillings: what a withdrawal can be. */
        fun wholeShillings(minor: Long): Long = minor - minor % FiatAmount.MINOR_PER_UNIT
    }
}

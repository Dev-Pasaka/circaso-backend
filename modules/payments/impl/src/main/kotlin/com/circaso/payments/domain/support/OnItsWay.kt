package com.circaso.payments.domain.support

import com.circaso.wallet.api.TransferSummary

/** What the wallet's states for a transfer mean for the order it names. */
internal object OnItsWay {
    private const val SUBMITTED = "SUBMITTED"
    private const val CONFIRMED = "CONFIRMED"
    private const val FAILED = "FAILED"

    fun isConfirmed(transfer: TransferSummary?): Boolean = transfer?.state == CONFIRMED

    fun isSubmitted(transfer: TransferSummary?): Boolean = transfer?.state == SUBMITTED

    /** Signed and sent, on chain or about to be: it can't be taken back. */
    fun hasLeft(transfer: TransferSummary?): Boolean = isSubmitted(transfer) || isConfirmed(transfer)

    /**
     * Whether it may still land: one not signed yet, or whose time to sign ran out, can turn out to have been signed.
     */
    fun mayLand(transfer: TransferSummary?): Boolean = transfer != null && transfer.state != FAILED
}

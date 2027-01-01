package com.circaso.ramp.domain.errors

import com.circaso.shared.DomainError
import com.circaso.shared.ErrorDetails
import com.circaso.shared.ErrorKind
import com.circaso.shared.FieldError

/** The ramp's own codes (Ramp → Error codes). */
sealed class RampError(
    override val code: String,
    override val message: String,
    override val kind: ErrorKind,
    override val details: ErrorDetails? = null,
) : DomainError {
    data object Unavailable : RampError(
        "ramp.unavailable",
        "Buying with M-Pesa isn't open to you yet.",
        ErrorKind.FORBIDDEN,
    )

    data object KycRequired : RampError(
        "ramp.kyc_required",
        "Verify your identity before you buy or sell.",
        ErrorKind.FORBIDDEN,
    )

    /** The user, or the identity they verified with, is barred from the ramp. */
    data object Blocked : RampError(
        "ramp.blocked",
        "You can't buy or sell here. Contact support if you think this is a mistake.",
        ErrorKind.FORBIDDEN,
    )

    /** Staff settle only an account held from its owner; this one isn't, or somebody just settled it. */
    data object VerificationNotHeld : RampError(
        "ramp.verification_not_held",
        "There is no owner to keep on this account. Reload it.",
        ErrorKind.CONFLICT,
    )

    /** The held verification moved since staff read it: what they decided on may be another check. */
    data object VerificationChanged : RampError(
        "ramp.verification_changed",
        "This verification changed since you opened it. Read it again before you decide.",
        ErrorKind.CONFLICT,
    )

    /** A reset would erase the owner's keys and the session their face is known from. */
    data object VerificationHeld : RampError(
        "ramp.verification_held",
        "This account is held because somebody else may have verified it. Keep the owner instead of resetting it.",
        ErrorKind.CONFLICT,
    )

    /** Somebody was verified on this account; one ADMIN can't reset it alone. */
    data object VerificationResetNeedsApproval : RampError(
        "ramp.verification_reset_needs_approval",
        "This account was verified before, so its reset has to be asked for and confirmed. Ask for it.",
        ErrorKind.CONFLICT,
    )

    /** Asked for with a second ADMIN though one is enough. */
    data object VerificationApprovalNotNeeded : RampError(
        "ramp.verification_approval_not_needed",
        "Nobody was verified on this account. You can reset it yourself.",
        ErrorKind.CONFLICT,
    )

    /** Only an approval that stands can be held back from a payment partner. */
    data object PersonNotVerified : RampError(
        "ramp.person_not_verified",
        "This person isn't verified, so there is nothing to clear.",
        ErrorKind.CONFLICT,
    )

    /** Nothing holds them, or it was cleared already. */
    data object PersonNotHeld : RampError(
        "ramp.person_not_held",
        "Nothing holds this person back. Reload them.",
        ErrorKind.CONFLICT,
    )

    /** Another check, or another cause, than staff read: what they decided on isn't what there is now. */
    data object PersonHoldChanged : RampError(
        "ramp.person_hold_changed",
        "What holds this person changed since you opened it. Read it again before you decide.",
        ErrorKind.CONFLICT,
    )

    /** The person, or an account they were matched with, is barred; only lifting that block changes it. */
    data object PersonBarred : RampError(
        "ramp.person_barred",
        "This person, or an account they were matched with, is blocked. Clearing never goes around a block.",
        ErrorKind.CONFLICT,
    )

    /** A blocklist, a sign of an attack, a screening hit, an age, or a match whose session or account isn't known. */
    data object PersonNotClearable : RampError(
        "ramp.person_not_clearable",
        "One of the causes can't be cleared by staff.",
        ErrorKind.CONFLICT,
    )

    /** The same code as [KycUnavailable], worded for staff: nothing was changed. */
    data object VerificationUnreadable : RampError(
        "ramp.kyc_unavailable",
        "The identity provider can't be asked right now, so nothing was changed. Try again in a moment.",
        ErrorKind.UPSTREAM,
    )

    /** The identity provider can't be reached right now. */
    data object KycUnavailable : RampError(
        "ramp.kyc_unavailable",
        "We couldn't start your verification. Try again in a moment.",
        ErrorKind.UPSTREAM,
    )

    /**
     * Identity checks can't run on this network yet: the provider's keys for its environment aren't on the server,
     * no workflow is named in the settings, or the server can't compute identity keys.
     */
    data object KycNotConfigured : RampError(
        "ramp.kyc_not_configured",
        "Identity verification isn't available yet. Try again later.",
        ErrorKind.UNAVAILABLE,
    )

    /** A recovery check of an account that was never verified for real, or whose verification staff have reset. */
    data object RecoveryNothingToCompare : RampError(
        "ramp.recovery_nothing_to_compare",
        "This account was never verified, so we can't check that it's yours.",
        ErrorKind.CONFLICT,
    )

    /** The person has done their part of the recovery check, or it is answered: there is nothing to start. */
    data object RecoveryCheckClosed : RampError(
        "ramp.recovery_check_closed",
        "This check is finished. There's nothing more to do for now.",
        ErrorKind.CONFLICT,
    )

    /** Every attempt of the recovery case is used. */
    data object RecoveryAttemptsExceeded : RampError(
        "ramp.recovery_attempts_exceeded",
        "You've used every try for this request.",
        ErrorKind.RATE_LIMITED,
    )

    class KycAttemptsExceeded(retryAfterSeconds: Long) :
        RampError(
            "ramp.kyc_attempts_exceeded",
            "You've tried to verify too many times today. Try again tomorrow.",
            ErrorKind.RATE_LIMITED,
            ErrorDetails(retryAfterSeconds = retryAfterSeconds),
        )

    data object AccountRestricted : RampError(
        "ramp.account_restricted",
        "Your account can't trade right now.",
        ErrorKind.FORBIDDEN,
    )

    data object WalletRequired : RampError(
        "ramp.wallet_required",
        "Set up your wallet on this chain first.",
        ErrorKind.CONFLICT,
    )

    data object ChainUnsupported : RampError(
        "ramp.chain_unsupported",
        "Buying isn't offered on that chain.",
        ErrorKind.INVALID,
    )

    data object OffRampUnavailable : RampError(
        "ramp.offramp_unavailable",
        "Selling isn't open yet.",
        ErrorKind.CONFLICT,
    )

    data object AmountInvalid : RampError("ramp.amount_invalid", "That amount isn't right.", ErrorKind.INVALID)

    data object LimitExceeded : RampError(
        "ramp.limit_exceeded",
        "That amount is outside your limits.",
        ErrorKind.INVALID,
    )

    /** The same code with the partner's live limits in it, which only the partner knows (E3). */
    class PartnerLimitExceeded(message: String, details: ErrorDetails?) :
        RampError("ramp.limit_exceeded", message, ErrorKind.INVALID, details)

    /** Selling through a payment partner (E3): a Safaricom M-Pesa number is needed. */
    data object PhoneUnsupported : RampError(
        "ramp.phone_unsupported",
        "Cashing out works with Safaricom M-Pesa numbers only.",
        ErrorKind.INVALID,
    )

    data object ConsentRequired : RampError(
        "ramp.consent_required",
        "Agree to share your details with the payment company first.",
        ErrorKind.FORBIDDEN,
    )

    data object ConsentOutdated : RampError(
        "ramp.consent_outdated",
        "This text has changed. Read it again.",
        ErrorKind.CONFLICT,
    )

    data object EmailUnconfirmed : RampError(
        "ramp.email_unconfirmed",
        "Confirm your email to continue.",
        ErrorKind.FORBIDDEN,
    )

    data object PartnerKycClosed : RampError(
        "ramp.partner_kyc_closed",
        "Topping up this way isn't open to you yet.",
        ErrorKind.FORBIDDEN,
    )

    data object PartnerKycUnavailable : RampError(
        "ramp.partner_kyc_unavailable",
        "We couldn't check your verification. Try again in a moment.",
        ErrorKind.UPSTREAM,
    )

    data object PriceChanged : RampError(
        "ramp.price_changed",
        "The price changed. Nothing was taken. Ask for a new one.",
        ErrorKind.CONFLICT,
    )

    data object PartnerUnavailable : RampError(
        "ramp.partner_unavailable",
        "Cashing out isn't available right now. Nothing left your wallet.",
        ErrorKind.UPSTREAM,
    )

    /** [PartnerUnavailable] for somebody buying: the same code, and what they need to hear. */
    data object PurchasePartnerUnavailable : RampError(
        "ramp.partner_unavailable",
        "Buying isn't available right now. Nothing was taken. Try again in a moment.",
        ErrorKind.UPSTREAM,
    )

    data object PurchasePhoneUnsupported : RampError(
        "ramp.phone_unsupported",
        "Buying works when your account's number is a Safaricom M-Pesa number.",
        ErrorKind.INVALID,
    )

    /** The partner wants to check the person's identity itself, on its own page. */
    data object PartnerKycRequired : RampError(
        "ramp.partner_kyc_required",
        "Our payment partner needs to check your identity first.",
        ErrorKind.FORBIDDEN,
    )

    data object PartnerKycRefused : RampError(
        "ramp.partner_kyc_refused",
        "Our payment partner can't take this amount from you right now.",
        ErrorKind.FORBIDDEN,
    )

    data object PromptNotAvailable : RampError(
        "ramp.prompt_not_available",
        "Another M-Pesa request can't be sent now.",
        ErrorKind.CONFLICT,
    )

    data object ConfirmNotAvailable : RampError(
        "ramp.confirm_not_available",
        "This payment can't be confirmed yet.",
        ErrorKind.CONFLICT,
    )

    data object MpesaCodeInvalid : RampError(
        "ramp.mpesa_code_invalid",
        "Enter the 10 letters and digits from your M-Pesa message.",
        ErrorKind.INVALID,
    )

    data object MpesaCodeNotNeeded : RampError(
        "ramp.mpesa_code_not_needed",
        "This order doesn't need an M-Pesa code.",
        ErrorKind.CONFLICT,
    )

    data object QuoteNotFound : RampError("ramp.quote_not_found", "We couldn't find that quote.", ErrorKind.NOT_FOUND)

    data object QuoteExpired : RampError(
        "ramp.quote_expired",
        "That price has expired. Ask for a new one.",
        ErrorKind.CONFLICT,
    )

    data object PhoneNotYours : RampError(
        "ramp.phone_not_yours",
        "Pay from the number your account is verified with.",
        ErrorKind.INVALID,
    )

    data object OrderInProgress : RampError(
        "ramp.order_in_progress",
        "Finish your current order first.",
        ErrorKind.CONFLICT,
    )

    data object NoMerchantAvailable : RampError(
        "ramp.no_merchant_available",
        "Nobody can fill that amount right now. Try a smaller amount or try again soon.",
        ErrorKind.CONFLICT,
    )

    class TooManyPrompts(retryAfterSeconds: Long) :
        RampError(
            "ramp.too_many_prompts",
            "Too many payment requests. Try again later.",
            ErrorKind.RATE_LIMITED,
            ErrorDetails(retryAfterSeconds = retryAfterSeconds),
        )

    data object OrderNotFound : RampError("ramp.order_not_found", "We couldn't find that order.", ErrorKind.NOT_FOUND)

    data object OrderNotCancellable : RampError(
        "ramp.order_not_cancellable",
        "This order can't be cancelled now.",
        ErrorKind.CONFLICT,
    )

    data object CollectionsUnavailable : RampError(
        "ramp.collections_unavailable",
        "We couldn't reach M-Pesa. Try again in a moment.",
        ErrorKind.UPSTREAM,
    )

    /** The provider refused the prompt for every merchant who could have taken the order; nothing was sent. */
    data object MerchantUnavailable : RampError(
        "ramp.merchant_unavailable",
        "We couldn't start this payment right now. Nothing was taken. Please try again in a moment.",
        ErrorKind.CONFLICT,
    )

    data object CustodyUnavailable : RampError(
        "ramp.custody_unavailable",
        "We couldn't reach the wallet service. Try again in a moment.",
        ErrorKind.UPSTREAM,
    )

    data object PricingUnavailable : RampError(
        "ramp.pricing_unavailable",
        "We can't price that right now. Try again in a moment.",
        ErrorKind.UPSTREAM,
    )

    // ---- the merchant portal ------------------------------------------------------------------------------

    data object SessionInvalid : RampError(
        "ramp.session_invalid",
        "Sign in to continue.",
        ErrorKind.UNAUTHORIZED,
    )

    data object CodeInvalid : RampError(
        "ramp.code_invalid",
        "That code isn't right, or it has expired.",
        ErrorKind.INVALID,
    )

    class CodeLocked(retryAfterSeconds: Long) :
        RampError(
            "ramp.code_locked",
            "Too many tries. Wait a little, then ask for a new code.",
            ErrorKind.RATE_LIMITED,
            ErrorDetails(retryAfterSeconds = retryAfterSeconds),
        )

    data object EmailUnavailable : RampError(
        "ramp.email_unavailable",
        "We couldn't send the code. Try again in a moment.",
        ErrorKind.UPSTREAM,
    )

    data object MerchantNotFound : RampError(
        "ramp.merchant_not_found",
        "We couldn't find that merchant.",
        ErrorKind.NOT_FOUND,
    )

    data object MerchantNotApproved : RampError(
        "ramp.merchant_not_approved",
        "Your account isn't approved to trade.",
        ErrorKind.FORBIDDEN,
    )

    data object MerchantNotReady : RampError(
        "ramp.merchant_not_ready",
        "This merchant hasn't applied yet.",
        ErrorKind.CONFLICT,
    )

    data object MerchantSetupIncomplete : RampError(
        "ramp.merchant_setup_incomplete",
        "Finish setting up first: a funded float wallet and a payment account.",
        ErrorKind.CONFLICT,
    )

    /** RM6 with the provider's service balance under the network's floor: the same code, the field says which step. */
    data object ProviderBalanceLow : RampError(
        "ramp.merchant_setup_incomplete",
        "Top up your service wallet at your payment provider before you go online.",
        ErrorKind.CONFLICT,
        ErrorDetails(fields = listOf(FieldError("provider_balance", "below the minimum needed to send prompts"))),
    )

    /** RM6 before the merchant's identity is verified on a network that requires it. */
    data object MerchantKycMissing : RampError(
        "ramp.merchant_setup_incomplete",
        "Verify your identity before you go online.",
        ErrorKind.CONFLICT,
        ErrorDetails(fields = listOf(FieldError("kyc", "identity not verified"))),
    )

    /** Staff approving a merchant whose identity isn't verified where a network that is open requires it. */
    class MerchantKycRequired(networks: String) :
        RampError(
            "ramp.merchant_kyc_required",
            "This merchant hasn't passed identity verification yet ($networks).",
            ErrorKind.CONFLICT,
            ErrorDetails(fields = listOf(FieldError("kyc", "not verified on $networks"))),
        )

    data object PinInvalid : RampError("ramp.pin_invalid", "That PIN isn't right.", ErrorKind.INVALID)

    class PinLocked(retryAfterSeconds: Long) :
        RampError(
            "ramp.pin_locked",
            "Too many wrong PINs. Try again later.",
            ErrorKind.RATE_LIMITED,
            ErrorDetails(retryAfterSeconds = retryAfterSeconds),
        )

    data object CredentialsRejected : RampError(
        "ramp.credentials_rejected",
        "PayHero didn't accept that username, password or channel.",
        ErrorKind.INVALID,
    )

    /** The server has no (valid) `RAMP_CREDENTIALS_MASTER_KEY`: nothing can be sealed or unlocked on it. */
    data object VaultUnavailable : RampError(
        "ramp.vault_unavailable",
        "Payment accounts can't be stored or unlocked right now.",
        ErrorKind.UPSTREAM,
    )

    // ---- staff --------------------------------------------------------------------------------------------

    class SettingsInvalid(field: String, problem: String) :
        RampError(
            "ramp.settings_invalid",
            "Those settings aren't valid: $field $problem.",
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError(field, problem))),
        )

    data object RoutingNotFound : RampError(
        "ramp.routing_not_found",
        "We couldn't find that routing decision.",
        ErrorKind.NOT_FOUND,
    )

    data object SettingsChanged : RampError(
        "ramp.settings_changed",
        "Someone else changed these settings. Read them again.",
        ErrorKind.CONFLICT,
    )

    // ---- selling (2026-11-23) ------------------------------------------------------------------------------

    /** Neither the provider's published payout fee nor staff's table covers the amount: a sale isn't quoted. */
    data object PayoutFeeUnavailable : RampError(
        "ramp.payout_fee_unavailable",
        "We can't price this sale right now. Try a different amount, or try again later.",
        ErrorKind.UPSTREAM,
    )

    /** A merchant asked for something that needs their unlocked payment account while they are offline. */
    data object MerchantOffline : RampError(
        "ramp.merchant_offline",
        "Go online with your PIN first: this uses your unlocked payment account.",
        ErrorKind.CONFLICT,
    )

    data object TestPayoutInProgress : RampError(
        "ramp.test_payout_in_progress",
        "A test payout is still going through. Check its result first.",
        ErrorKind.CONFLICT,
    )

    data object TestPayoutNotFound : RampError(
        "ramp.test_payout_not_found",
        "We couldn't find that test payout.",
        ErrorKind.NOT_FOUND,
    )

    // ---- top-ups (2026-11-23) ------------------------------------------------------------------------------

    /** A top-up's amount outside the limits, or with cents. */
    class TopUpAmountInvalid(minShillings: Long, maxShillings: Long) :
        RampError(
            "ramp.amount_invalid",
            "Top up between KES $minShillings and KES $maxShillings, in whole shillings.",
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError("amountMinor", "KES $minShillings to $maxShillings, whole"))),
        )

    /** A top-up while offline, without the PIN that unlocks the account for it: the same code as going offline. */
    data object TopUpPinRequired : RampError(
        "ramp.merchant_offline",
        "Enter your PIN to top up while you're offline, or go online first.",
        ErrorKind.CONFLICT,
        ErrorDetails(fields = listOf(FieldError("pin", "required while you are offline"))),
    )

    /** A payment-wallet top-up before the FinoQ account id is saved (it names the wallet). */
    data object TopUpAccountMissing : RampError(
        "ramp.merchant_setup_incomplete",
        "Add your FinoQ account id first (Settings, Payments).",
        ErrorKind.CONFLICT,
        ErrorDetails(fields = listOf(FieldError("accountId", "required to top up a FinoQ wallet"))),
    )

    data object TopUpInProgress : RampError(
        "ramp.topup_in_progress",
        "A top-up of this wallet is still waiting for M-Pesa. Finish it on your phone, or wait a moment.",
        ErrorKind.CONFLICT,
    )

    data object TopUpNotFound : RampError(
        "ramp.topup_not_found",
        "We couldn't find that top-up.",
        ErrorKind.NOT_FOUND,
    )

    /** The payout account id isn't one: FinoQ numbers accounts with digits. */
    data object PayoutAccountInvalid : RampError(
        "ramp.payout_account_invalid",
        "That account id isn't right: it is the number of your account on the FinoQ dashboard.",
        ErrorKind.INVALID,
        ErrorDetails(fields = listOf(FieldError("accountId", "digits only"))),
    )

    // ---- resolving an order (RO4) --------------------------------------------------------------------------

    /** The resolution doesn't apply to this order as it stands (not in review, nothing to refund, …). */
    class ResolutionInvalid(problem: String) :
        RampError(
            "ramp.resolution_invalid",
            "That can't be done to this order: $problem.",
            ErrorKind.CONFLICT,
        )

    data object ReceiptRequired : RampError(
        "ramp.receipt_required",
        "Marking an order paid needs the M-Pesa receipt you saw.",
        ErrorKind.INVALID,
        ErrorDetails(fields = listOf(FieldError("receipt", "required"))),
    )

    /** A refund staff asked for while the provider says the payout was paid, or may still be. */
    data object PayoutMayBePaid : RampError(
        "ramp.payout_may_be_paid",
        "The provider says this payout was paid or is still going through: it can't be refunded.",
        ErrorKind.CONFLICT,
    )

    // ---- float withdrawals (2026-11-24) ----

    class WithdrawAmountInvalid(minMinor: Long, minAmount: String) :
        RampError(
            "ramp.amount_invalid",
            "Withdraw at least $minAmount USDC.",
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError("amountMinor", "at least $minMinor"))),
        )

    /** More than the float's free part: what open orders hold and Circaso's unswept share are never withdrawn. */
    class InsufficientFloat(freeMinor: Long, freeAmount: String) :
        RampError(
            "ramp.insufficient_float",
            "You can withdraw up to $freeAmount USDC: the rest is held for open orders and Circaso's share.",
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError("amountMinor", "at most $freeMinor"))),
        )

    class WithdrawLimitExceeded(leftMinor: Long, leftAmount: String) :
        RampError(
            "ramp.limit_exceeded",
            "That's over today's withdrawal limit: you can withdraw $leftAmount USDC more today.",
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError("amountMinor", "at most $leftMinor today"))),
        )

    class AddressInvalid(problem: String) :
        RampError(
            "ramp.address_invalid",
            "That isn't a valid address on this network: $problem.",
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError("address", problem))),
        )

    data object DestinationOwnFloat : RampError(
        "ramp.destination_own_float",
        "That's your float wallet's own address. Add the address you want the USDC sent to.",
        ErrorKind.INVALID,
        ErrorDetails(fields = listOf(FieldError("address", "your float wallet"))),
    )

    data object DestinationExists : RampError(
        "ramp.destination_exists",
        "You've already saved that address.",
        ErrorKind.CONFLICT,
    )

    class DestinationsFull(max: Int) :
        RampError(
            "ramp.destinations_full",
            "You can save up to $max addresses. Remove one first.",
            ErrorKind.CONFLICT,
        )

    data object DestinationNotFound : RampError(
        "ramp.destination_not_found",
        "We couldn't find that address.",
        ErrorKind.NOT_FOUND,
    )

    /** The address is still in its cooling-off delay. */
    class DestinationNotReady(usableAt: String) :
        RampError(
            "ramp.destination_not_ready",
            "This address can be used from $usableAt.",
            ErrorKind.CONFLICT,
            ErrorDetails(fields = listOf(FieldError("destinationId", "usable from $usableAt"))),
        )

    data object WithdrawalNotFound : RampError(
        "ramp.withdrawal_not_found",
        "We couldn't find that withdrawal.",
        ErrorKind.NOT_FOUND,
    )

    // ---- merchant security (2026-11-24) ----

    /** Staff require a passkey for this action and the merchant has none. */
    data object PasskeyRequired : RampError(
        "ramp.passkey_required",
        "Add a passkey in Settings, Security first: Circaso requires one for this.",
        ErrorKind.FORBIDDEN,
    )

    /** The merchant has a passkey, so this action needs it as well as the PIN. */
    data object StepUpRequired : RampError(
        "ramp.step_up_required",
        "Confirm this with your passkey.",
        ErrorKind.FORBIDDEN,
        ErrorDetails(fields = listOf(FieldError("passkey", "required"))),
    )

    /** The passkey confirmation is missing its challenge, expired, used already, made for another request, or wrong. */
    data object StepUpInvalid : RampError(
        "ramp.step_up_invalid",
        "Your passkey couldn't confirm this. Try again.",
        ErrorKind.FORBIDDEN,
        ErrorDetails(fields = listOf(FieldError("passkey", "invalid"))),
    )

    /** A new passkey that didn't check out (another site's, no user verification, a reused credential). */
    data object PasskeyInvalid : RampError(
        "ramp.passkey_invalid",
        "That passkey couldn't be added. Try again.",
        ErrorKind.INVALID,
    )

    data object PasskeyNotFound : RampError(
        "ramp.passkey_not_found",
        "We couldn't find that passkey.",
        ErrorKind.NOT_FOUND,
    )

    class PasskeysFull(max: Int) :
        RampError(
            "ramp.passkeys_full",
            "You can keep at most $max passkeys. Remove one first.",
            ErrorKind.CONFLICT,
        )

    /** Passkey sign-in: no passkey of any merchant answered. */
    data object PasskeySignInFailed : RampError(
        "ramp.passkey_sign_in_failed",
        "That passkey didn't sign you in. Use your email code instead.",
        ErrorKind.UNAUTHORIZED,
    )

    /** "This wasn't me" locked the merchant's withdrawals; only Circaso can lift it. */
    data object WithdrawalsLocked : RampError(
        "ramp.withdrawals_locked",
        "Withdrawals are locked on your account. Contact Circaso support to unlock them.",
        ErrorKind.FORBIDDEN,
    )

    data object LockLinkInvalid : RampError(
        "ramp.lock_link_invalid",
        "This link isn't valid. Contact Circaso support.",
        ErrorKind.INVALID,
    )

    data object LockLinkExpired : RampError(
        "ramp.lock_link_expired",
        "This link has expired. Contact Circaso support to lock your account.",
        ErrorKind.INVALID,
    )

    data object NotLocked : RampError(
        "ramp.not_locked",
        "This merchant's withdrawals aren't locked.",
        ErrorKind.CONFLICT,
    )

    // ---- M-Pesa withdrawals from the FinoQ payment wallet (RM22, RM23; 2026-12-30) ----

    /** Not a Kenyan mobile number (`07…`, `01…`, `254…` or `+254…`, nine digits after 254). */
    data object PhoneInvalid : RampError(
        "ramp.phone_invalid",
        "Enter a Kenyan M-Pesa number, like 0712 345 678.",
        ErrorKind.INVALID,
        ErrorDetails(fields = listOf(FieldError("phone", "a Kenyan mobile number"))),
    )

    data object PayoutNumberExists : RampError(
        "ramp.destination_exists",
        "You've already saved that number.",
        ErrorKind.CONFLICT,
    )

    class PayoutNumbersFull(max: Int) :
        RampError(
            "ramp.destinations_full",
            "You can save up to $max M-Pesa numbers. Remove one first.",
            ErrorKind.CONFLICT,
        )

    data object PayoutNumberNotFound : RampError(
        "ramp.destination_not_found",
        "We couldn't find that M-Pesa number.",
        ErrorKind.NOT_FOUND,
    )

    /** The number is still in its cooling-off delay. */
    class PayoutNumberNotReady(usableAt: String) :
        RampError(
            "ramp.destination_not_ready",
            "This number can be used from $usableAt.",
            ErrorKind.CONFLICT,
            ErrorDetails(fields = listOf(FieldError("numberId", "usable from $usableAt"))),
        )

    /** Outside KES [min] to [max] a withdrawal, or not whole shillings; [problem] is the field's own words. */
    class KesAmountInvalid(text: String, problem: String) :
        RampError(
            "ramp.amount_invalid",
            text,
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError("amountMinor", problem))),
        )

    /** More than the payment wallet's free part (less what open sales and their fees hold, and this one's fee). */
    class InsufficientBalance(val freeMinor: Long, freeShown: String) :
        RampError(
            "ramp.insufficient_balance",
            "You can withdraw up to $freeShown: the rest is held for open sales and the payout fee.",
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError("amountMinor", "at most $freeMinor"))),
        )

    class KesLimitExceeded(val leftMinor: Long, leftShown: String) :
        RampError(
            "ramp.limit_exceeded",
            "That's over today's withdrawal limit: you can withdraw $leftShown more today.",
            ErrorKind.INVALID,
            ErrorDetails(fields = listOf(FieldError("amountMinor", "at most $leftMinor today"))),
        )

    data object KesWithdrawalInProgress : RampError(
        "ramp.kes_withdrawal_in_progress",
        "A withdrawal is still on its way. Wait for it to finish first.",
        ErrorKind.CONFLICT,
    )

    /** The FinoQ payment wallet couldn't be read, so nothing can say what is free. */
    data object BalanceUnavailable : RampError(
        "ramp.balance_unavailable",
        "We couldn't read your FinoQ payment wallet. Try again in a moment.",
        ErrorKind.UPSTREAM,
    )

    data object KesWithdrawalNotFound : RampError(
        "ramp.withdrawal_not_found",
        "We couldn't find that withdrawal.",
        ErrorKind.NOT_FOUND,
    )
}

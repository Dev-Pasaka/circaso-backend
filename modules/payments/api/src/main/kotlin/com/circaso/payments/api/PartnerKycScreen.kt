package com.circaso.payments.api

import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId

/**
 * The person's side of a partner's own identity check, for the ramp, which has the app's routes: agreeing that the
 * partner is told who they are, where they stand there, and the partner's own page. Errors carry [PaymentErrorCodes].
 */
interface PartnerKycScreen {
    /** Asks the partner at most every few seconds; in between it repeats what the partner last said. */
    suspend fun view(userId: UserId, network: Network): Resource<PartnerKycView>

    /** Records that the person agreed to [version] of the wording, then answers as [view]. */
    suspend fun agree(
        userId: UserId,
        network: Network,
        version: String,
    ): Resource<PartnerKycView>

    /** A link to the partner's own page, asked for anew each time. */
    suspend fun page(userId: UserId, network: Network): Resource<PartnerKycPage>
}

/** Where a person stands, in general rather than for one amount, which [PartnerKyc] answers. */
enum class PartnerKycState {
    /** Not offered to this person. */
    OFF,

    /** Our own identity check comes first. */
    VERIFY_FIRST,
    CONSENT,
    NEEDS_PAGE,
    PENDING,
    PASSED,
    NOT_NEEDED,

    /** Our own check leaves a question that staff have to look at. */
    HELD,

    /** No tries left at the partner, and waiting gives none. */
    LIMIT,
}

/** [partnerName] is null while [state] is [PartnerKycState.OFF]; [consent] is there when it is the next step. */
data class PartnerKycView(
    val state: PartnerKycState,
    val partnerName: String? = null,
    val consent: PartnerKycWording? = null,
)

/** What a person agrees to before they top up through a partner. */
data class PartnerKycWording(
    val version: String,
    val title: String,
    val text: String,
    val shares: List<SharedDetail>,
)

/** [url] opens somebody's identity check: for its person only, and never stored or logged. Null: nothing to open. */
class PartnerKycPage(val state: PartnerKycState, val url: String?) {
    override fun toString(): String = "PartnerKycPage($state, ***)"
}

/**
 * Whether we ourselves stand behind a person before a partner is told of them: asked of the module that keeps the
 * block list and our identity checks (the ramp binds it). It answers with a standing only, never with a detail of the
 * person. Without it nobody is named to a partner.
 */
interface PartnerKycPolicy {
    /** As our own rows have it: cheap, and enough to show a screen. */
    suspend fun known(userId: UserId, network: Network): PartnerKycStanding

    /** With the identity provider asked again. The only answer on which a partner may be told of the person. */
    suspend fun confirmed(userId: UserId, network: Network): PartnerKycStanding
}

enum class PartnerKycStanding {
    CLEAR,
    IDENTITY_REQUIRED,
    BLOCKED,

    /** Verified, and seen on another account, a blocklist or a suspect document. */
    UNDER_REVIEW,

    /** A no, like the others. */
    CANT_SAY,
}

/** Told when somebody's state at a partner changed, so that their app hears of it (the ramp binds it). */
fun interface PartnerKycListener {
    suspend fun stateMoved(
        userId: UserId,
        network: Network,
        state: PartnerKycState,
    )
}

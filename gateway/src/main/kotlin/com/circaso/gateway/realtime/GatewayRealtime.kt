package com.circaso.gateway.realtime

import com.circaso.assistant.api.AssistantFrames
import com.circaso.assistant.api.AssistantStatusFrame
import com.circaso.calls.api.CallFrames
import com.circaso.calls.api.CallRingStoppedFrame
import com.circaso.calls.api.CallRingingFrame
import com.circaso.calls.api.CallSnapshot
import com.circaso.chama.api.ChamaFrames
import com.circaso.chama.api.ContributionAddedFrame
import com.circaso.chama.api.RequestUpdatedFrame
import com.circaso.identity.api.PushRegistrations
import com.circaso.integrations.api.PushGateway
import com.circaso.integrations.api.PushMessage
import com.circaso.integrations.api.PushPayload
import com.circaso.integrations.api.PushPlatform
import com.circaso.integrations.api.PushTarget
import com.circaso.integrations.api.VoipPushGateway
import com.circaso.integrations.api.VoipPushResult
import com.circaso.integrations.api.VoipRing
import com.circaso.integrations.api.VoipRingEnded
import com.circaso.messaging.api.InviteReceivedFrame
import com.circaso.messaging.api.MemberAddedFrame
import com.circaso.messaging.api.MessageNewFrame
import com.circaso.ramp.api.KycUpdatedFrame
import com.circaso.ramp.api.OrderUpdatedFrame
import com.circaso.ramp.api.RampFrames
import com.circaso.shared.Realtime
import com.circaso.shared.RealtimeEnvelope
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.decodeData
import com.circaso.spaces.api.InvitedFrame
import com.circaso.spaces.api.MembershipUpdatedFrame
import com.circaso.spaces.api.PostNewFrame
import com.circaso.spaces.api.PriceChangedFrame
import com.circaso.spaces.api.ReportResolvedFrame
import com.circaso.spaces.api.RequestNewFrame
import com.circaso.spaces.api.SpacesFrames
import com.circaso.status.api.MomentKeyRequestedFrame
import com.circaso.status.api.MomentViewedFrame
import com.circaso.status.api.StatusFrames
import com.circaso.support.api.SupportFrames
import com.circaso.support.api.TicketRepliedFrame
import com.circaso.users.api.ConnectionAddedFrame
import com.circaso.users.api.ContactJoinedFrame
import com.circaso.users.api.UsersFrames
import com.circaso.wallet.api.PaymentReceivedFrame
import com.circaso.wallet.api.SetupRequestedFrame
import com.circaso.wallet.api.TransferUpdatedFrame
import com.circaso.wallet.api.WalletFrames
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.KSerializer
import net.logstash.logback.argument.StructuredArguments.kv
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

private val log = LoggerFactory.getLogger("com.circaso.gateway.realtime.GatewayRealtime")

/** How many offline users get their push at the same time when one frame goes to many. */
private const val PUSH_BATCH = 100

/** Messaging's pushes wake the app, which fetches and decrypts; this text shows only if it can't. */
private const val NEW_MESSAGE = "New message"

/**
 * The most ciphertext a message push carries (base64 characters): APNs and FCM take 4 KB in all, and the ids, the
 * alert and `aps` need the rest. A text message of a few hundred characters fits; a longer one is worded by name.
 */
private const val PUSH_CIPHERTEXT_MAX_CHARS = 2_800

/** A support reply's push: from the team, as the app shows staff replies; a tap opens the ticket. */
private const val SUPPORT_TITLE = "Circaso Support"
private const val SUPPORT_TICKET_KIND = "support.ticket"

/** An incoming call is worth nothing after its 45-second ring, so the vendor may not hold it for longer. */
private const val RING_TTL_SECONDS = 45L

/**
 * What modules call to tell a user something now: to the socket when the user has one open, and to push when the
 * frame is marked push-worthy and either no socket is open or the phone said Circaso is in the background
 * (`system/app.state`, 2026-11-13): a backgrounded app's socket stays open, so the frame arrived and was acked
 * ("delivered") while nothing showed until the socket's ping timed out. Silent pushes stay socket-only then. A frame that reaches neither is recovered by the module's replay when
 * the phone reconnects. An incoming call is pushed whether or not a socket is open (2026-11-11); to an iPhone with a
 * PushKit token it rings through [voip] (decision 2026-11-08), and through [push] only when that is off or fails.
 */
class GatewayRealtime(
    private val hub: SocketHub,
    private val push: PushGateway,
    private val registrations: PushRegistrations,
    private val voip: VoipPushGateway,
) : Realtime {
    override suspend fun deliver(userId: UserId, envelope: RealtimeEnvelope): Resource<Unit> {
        if (isRingStopped(envelope)) {
            hub.deliver(userId, envelope)
            stopIphoneRing(userId, envelope)
            return Resource.success(Unit)
        }
        val presence = hub.deliverTo(userId, envelope)
        if (presence != SocketPresence.NONE) ringWithSocket(userId, envelope)
        if (presence == SocketPresence.FOREGROUND) return Resource.success(Unit)
        val message = pushFor(envelope, userId) ?: return Resource.success(Unit)
        if (presence == SocketPresence.BACKGROUND && !pushedWhileAway(envelope, message)) return Resource.success(Unit)
        pushTo(userId, message, envelope, presence)
        return Resource.success(Unit)
    }

    override suspend fun deliverMany(userIds: Collection<UserId>, envelope: RealtimeEnvelope): Resource<Unit> {
        hub.deliverMany(userIds, envelope)
        if (isRingStopped(envelope)) {
            userIds.distinct().forEach { stopIphoneRing(it, envelope) }
            return Resource.success(Unit)
        }
        // Only users this frame would push to are looked up, so receipts and typing cost one publish and no reads.
        val candidates = userIds.distinct().mapNotNull { userId -> pushFor(envelope, userId)?.let { userId to it } }
        if (candidates.isEmpty()) return Resource.success(Unit)
        // One pipelined read for the whole group: who has a socket, and who of those said Circaso is in the background.
        val presence = hub.socketPresence(candidates.map { it.first })

        fun of(userId: UserId) = presence[userId] ?: SocketPresence.NONE
        val pushes =
            candidates.filter { (userId, message) ->
                when (of(userId)) {
                    SocketPresence.NONE -> true
                    SocketPresence.BACKGROUND -> pushedWhileAway(envelope, message)
                    SocketPresence.FOREGROUND -> false
                }
            }
        candidates
            .filter { (userId, _) ->
                of(userId) != SocketPresence.NONE
            }.forEach { (userId, _) -> ringWithSocket(userId, envelope) }
        pushes.chunked(PUSH_BATCH).forEach { batch ->
            coroutineScope {
                batch.map { (userId, message) -> async { pushTo(userId, message, envelope, of(userId)) } }.awaitAll()
            }
        }
        return Resource.success(Unit)
    }

    /**
     * To a phone whose socket is open but whose app is in the background, everything that shows something is pushed
     * (the app shows nothing for a frame alone, and iOS has suspended it). Not a silent push (key requests: the open
     * socket already carries them), not a ring (pushed by [ringWithSocket]) and not a sign-out (the socket closes).
     */
    private fun pushedWhileAway(envelope: RealtimeEnvelope, message: PushMessage): Boolean =
        !message.silent && !isRing(envelope) && !(envelope.module == "system" && envelope.type == "session.revoked")

    private fun isRing(envelope: RealtimeEnvelope) =
        envelope.module == CallFrames.MODULE && envelope.type == CallFrames.RINGING

    /**
     * [envelope] and [presence], when given, write a `push.sent` line: the push's kind and message id, why it went (no
     * socket, or the app in the background), how long after the frame was made it was handed to the vendor
     * (`afterFrameMs`) and how long the vendor took (`sendMs`). Ids only, never content.
     */
    private suspend fun pushTo(
        userId: UserId,
        message: PushMessage,
        envelope: RealtimeEnvelope? = null,
        presence: SocketPresence? = null,
    ) {
        val target = registrations.pushTarget(userId) ?: return
        val platform = if (target.platform.equals("ios", ignoreCase = true)) PushPlatform.IOS else PushPlatform.ANDROID
        if (platform == PushPlatform.IOS && rangByVoip(userId, target.voipToken, message)) return
        val token = target.token ?: return
        val started = System.nanoTime()
        val result = push.send(PushTarget(platform, token), message)
        if (result is Resource.Error) log.warn("push failed: code={}", result.error.code)
        if (envelope != null && result is Resource.Success) {
            log.info(
                "push.sent",
                kv("kind", "push"),
                kv("frame", "${envelope.module}.${envelope.type}"),
                kv("pushKind", message.data.kind),
                kv("messageId", message.data.messageId),
                kv("userId", userId.toString()),
                kv("platform", platform.name.lowercase()),
                kv("reason", if (presence == SocketPresence.BACKGROUND) "background" else "no-socket"),
                kv("afterFrameMs", Duration.between(envelope.ts, Instant.now()).toMillis()),
                // A chat message: from the moment the server took it (its `sentAt`) to the push handed over.
                kv("afterSentMs", sentAt(envelope)?.let { Duration.between(it, Instant.now()).toMillis() }),
                kv("sendMs", (System.nanoTime() - started) / 1_000_000),
            )
        }
    }

    /**
     * A ring is always pushed, even to a phone whose socket still looks open (iPhone 2026-11-08, Android 2026-11-11).
     * A phone that just left the app keeps a socket that looks open here until the ping times out, while iOS has
     * suspended the app and Android may have frozen it, so the frame alone rang nothing visible. An iPhone gets the
     * VoIP push (CallKit), Android the FCM `call.ringing` (its full-screen call notification). Each app treats the frame
     * and the push for the same call as one ring, and Android shows no notification over its own answer screen.
     */
    private suspend fun ringWithSocket(userId: UserId, envelope: RealtimeEnvelope) {
        if ("${envelope.module}.${envelope.type}" != "${CallFrames.MODULE}.${CallFrames.RINGING}") return
        val message = pushFor(envelope, userId) ?: return
        pushTo(userId, message)
    }

    private fun isRingStopped(envelope: RealtimeEnvelope) =
        envelope.module == CallFrames.MODULE && envelope.type == CallFrames.RING_STOPPED

    /**
     * A ring that stopped (the caller hung up, the call ended, the ring ran out) goes to an iPhone with a PushKit token
     * as an "ended" VoIP push, socket or not (2026-11-09): its ring came by VoIP whatever its socket looked like (see
     * [ringWithSocket]), and a suspended app hears nothing else, so CallKit rang on after the caller had hung up.
     * Android stops from the frame or the FCM `call.ended`/`call.missed` that `call.ended` brings.
     */
    private suspend fun stopIphoneRing(userId: UserId, envelope: RealtimeEnvelope) {
        if (!voip.enabled) return
        val frame = decode(CallRingStoppedFrame.serializer(), envelope) ?: return
        val target = registrations.pushTarget(userId) ?: return
        if (!target.platform.equals("ios", ignoreCase = true)) return
        val token = target.voipToken ?: return
        val ended = VoipRingEnded(frame.callId.toString(), frame.chatId.toString(), frame.reason)
        if (voip.ended(token, ended) == VoipPushResult.TOKEN_INVALID) registrations.forgetVoipToken(userId, token)
    }

    /**
     * A ring to an iPhone goes as a PushKit VoIP push when it registered a token and APNs is configured; true when
     * APNs took it, so the FCM ring isn't sent too (the phone would ring twice). A token APNs refuses is forgotten;
     * either failure falls back to the FCM ring. Every other push, `call.missed` and `call.ended` included, is FCM's.
     */
    private suspend fun rangByVoip(
        userId: UserId,
        voipToken: String?,
        message: PushMessage,
    ): Boolean {
        if (voipToken == null || !voip.enabled) return false
        val ids = message.data
        if (ids.kind != RINGING_KIND) return false
        val ring =
            VoipRing(
                callId = ids.callId ?: return false,
                chatId = ids.chatId ?: return false,
                callKind = ids.callKind ?: return false,
                callerName = ids.callerName ?: return false,
            )
        return when (voip.ring(voipToken, ring)) {
            VoipPushResult.SENT -> {
                true
            }

            VoipPushResult.TOKEN_INVALID -> {
                registrations.forgetVoipToken(userId, voipToken)
                false
            }

            VoipPushResult.FAILED -> {
                false
            }
        }
    }

    /**
     * The frames worth a push when the phone is offline (Realtime and push → Events identity and users send;
     * Messaging → Socket frames; Wallet → Realtime frames). Messaging's pushes carry ids, never text from the chat;
     * the wallet's never carry an amount.
     */
    private fun pushFor(frame: RealtimeEnvelope, recipient: UserId): PushMessage? =
        when ("${frame.module}.${frame.type}") {
            "system.session.revoked" -> {
                PushMessage("Signed out", "Circaso was opened on another phone.", PushPayload(kind = "session.revoked"))
            }

            "${UsersFrames.MODULE}.${UsersFrames.CONTACT_JOINED}" -> {
                val joined = decode(ContactJoinedFrame.serializer(), frame)
                val name = joined?.displayName
                // Data-only (2026-11-14): the phone names them as it knows them and shows their photo; the text here is
                // the fallback for a phone that can't.
                PushMessage(
                    "Circaso",
                    "${name ?: "Someone you know"} is on Circaso",
                    PushPayload(kind = "contact.joined", userId = joined?.userId?.toString()),
                    dataOnly = joined?.userId != null,
                )
            }

            "${UsersFrames.MODULE}.${UsersFrames.CONNECTION_ADDED}" -> {
                val added = decode(ConnectionAddedFrame.serializer(), frame)
                val name = added?.displayName
                PushMessage(
                    "Circaso",
                    "${name ?: "Someone"} connected with you",
                    PushPayload(kind = "connection.added", userId = added?.userId?.toString()),
                    dataOnly = added?.userId != null,
                )
            }

            "messaging.${MessageNewFrame.TYPE}" -> {
                decode(MessageNewFrame.serializer(), frame)?.let(::newMessagePush)
            }

            "messaging.${MemberAddedFrame.TYPE}" -> {
                decode(MemberAddedFrame.serializer(), frame)?.let { addedToGroupPush(it, recipient) }
            }

            "messaging.${InviteReceivedFrame.TYPE}" -> {
                decode(InviteReceivedFrame.serializer(), frame)?.let(::invitePush)
            }

            "${ChamaFrames.MODULE}.${ChamaFrames.CONTRIBUTION_ADDED}" -> {
                // to the other members; the contributor already knows. Data-only (2026-11-06): the phone names the group
                // (sealed, so never here) and the amount, in the person's currency, from the member's card in the chat.
                decode(ContributionAddedFrame.serializer(), frame)?.takeIf { it.userId != recipient }?.let {
                    val ids =
                        PushPayload(
                            kind = CONTRIBUTION_KIND,
                            chatId = it.chatId.toString(),
                            userId = it.userId.toString(),
                        )
                    PushMessage(it.goalName, "${it.displayName} added to ${it.goalName}", ids, dataOnly = true)
                }
            }

            "${ChamaFrames.MODULE}.${ChamaFrames.REQUEST_UPDATED}" -> {
                decode(RequestUpdatedFrame.serializer(), frame)?.let { requestPush(it, recipient) }
            }

            // A reaction added or changed on my moment (Pasaka, 2026-11-03): the module names the viewer only then. A
            // plain view or a cleared reaction never pushes; replies are chat messages and push as such.
            "${StatusFrames.MODULE}.${StatusFrames.VIEWED}" -> {
                decode(MomentViewedFrame.serializer(), frame)?.let(::reactionPush)
            }

            // Someone's new phone can't open my moments (2026-11-08): wake my phone to seal fresh copies for them, with
            // nothing shown. Without it the request waited for me to open Circaso, and their list stayed empty.
            "${StatusFrames.MODULE}.${StatusFrames.KEY_REQUESTED}" -> {
                decode(MomentKeyRequestedFrame.serializer(), frame)?.let(::keyRequestPush)
            }

            "${CallFrames.MODULE}.${CallFrames.RINGING}" -> {
                decode(CallRingingFrame.serializer(), frame)?.let(::ringingPush)
            }

            "${CallFrames.MODULE}.${CallFrames.ENDED}" -> {
                decode(CallSnapshot.serializer(), frame)?.let { endedCallPush(it, recipient) }
            }

            "${WalletFrames.MODULE}.${WalletFrames.TRANSFER_UPDATED}" -> {
                decode(TransferUpdatedFrame.serializer(), frame)?.let(::transferPush)
            }

            // The end of a purchase with M-Pesa (decision 2026-11-22), to the buyer. Never an amount on the lock screen.
            "${RampFrames.MODULE}.${RampFrames.ORDER_UPDATED}" -> {
                decode(OrderUpdatedFrame.serializer(), frame)?.let(::rampOrderPush)
            }

            // The outcome of an identity check for the ramp (decision 2026-11-22). Never why, on the lock screen.
            "${RampFrames.MODULE}.${RampFrames.KYC_UPDATED}" -> {
                decode(KycUpdatedFrame.serializer(), frame)?.let(::rampKycPush)
            }

            "${WalletFrames.MODULE}.${WalletFrames.PAYMENT_RECEIVED}" -> {
                val received = decode(PaymentReceivedFrame.serializer(), frame)
                val name = received?.fromName
                // A group wallet's money is pushed to its signer (decision 2026-11-03). The group's name is sealed, so
                // the server never has it: the text says "a group wallet". A space's name is no secret, so its push names it.
                val text =
                    when {
                        received?.spaceName != null && name != null -> "$name paid ${received.spaceName}"
                        received?.spaceName != null -> "${received.spaceName} received money"
                        received?.walletId != null && name != null -> "$name paid into a group wallet"
                        received?.walletId != null -> "A group wallet received money"
                        name != null -> "$name sent you money"
                        else -> "You received money"
                    }
                // The coins sound (decision 2026-10-31): iOS plays it from the app; Android gets the push as data and
                // plays it itself, or the usual sound when the person turned it off. No amount in a push, ever.
                PushMessage(
                    "Circaso",
                    text,
                    // Ids for the phone (2026-11-06): it reads the amount from the chat's card or the wallet's record and
                    // words it in the person's currency; a tap opens the chat at the card, or the payment's details.
                    PushPayload(
                        kind = PAYMENT_RECEIVED_KIND,
                        chatId = received?.chatId,
                        transferId = received?.transferId?.toString(),
                        transactionId = received?.transactionId,
                        walletId = received?.walletId?.toString(),
                        network = received?.network,
                    ),
                    dataOnly = true,
                    sound = MONEY_SOUND,
                )
            }

            // Asha is back after maintenance (decision 2026-11-07): once per person who met her down. No personal
            // data, so the same words show with Notification privacy on; `asha.back` opens Asha.
            "${AssistantFrames.MODULE}.${AssistantFrames.STATUS}" -> {
                decode(AssistantStatusFrame.serializer(), frame)?.takeIf { it.available }?.let {
                    PushMessage(ASHA_BACK_TITLE, ASHA_BACK_BODY, PushPayload(kind = ASHA_BACK_KIND))
                }
            }

            // Support replied on a ticket (decision 2026-11-08): the ticket's number and id only, never its text, which
            // may hold what the user wrote about their money. `ticket.updated` (a status change) is not worth a push.
            "${SupportFrames.MODULE}.${SupportFrames.TICKET_REPLIED}" -> {
                decode(TicketRepliedFrame.serializer(), frame)?.let {
                    PushMessage(
                        SUPPORT_TITLE,
                        "We replied to your ticket ${it.number}.",
                        PushPayload(kind = SUPPORT_TICKET_KIND, ticketId = it.ticketId.toString()),
                    )
                }
            }

            "${WalletFrames.MODULE}.${WalletFrames.SETUP_REQUESTED}" -> {
                val requested = decode(SetupRequestedFrame.serializer(), frame)
                val name = requested?.fromName ?: "Someone"
                PushMessage(
                    "Circaso",
                    "$name wants to send you money. Set up your wallet",
                    PushPayload(kind = "wallet.setup", network = requested?.network),
                )
            }

            else -> {
                if (frame.module == SpacesFrames.MODULE) spacePush(frame, recipient) else null
            }
        }

    /**
     * Spaces' pushes (Spaces API → Pushes). Space content isn't end-to-end encrypted, so the text may name the space
     * and the people in it; a payment amount never shows. Each carries `kind` and `spaceId` for the tap.
     */
    private fun spacePush(frame: RealtimeEnvelope, recipient: UserId): PushMessage? =
        when (frame.type) {
            SpacesFrames.POST_NEW -> {
                decode(
                    PostNewFrame.serializer(),
                    frame,
                )?.takeIf { it.notify && it.post.author.userId != recipient }?.let {
                    // Lock-screen privacy (decision 2026-11-05): only a public space's push shows what was posted.
                    val text =
                        if (it.visibility == "PUBLIC") {
                            val what =
                                it.post.text?.take(POST_PREVIEW) ?: mediaWord(
                                    it.post.media
                                        .firstOrNull()
                                        ?.kind,
                                )
                            "${it.post.author.displayName}: $what"
                        } else {
                            "New post in ${it.spaceName}"
                        }
                    spaceMessage(it.spaceName, text, "space.post", it.spaceId.toString())
                }
            }

            SpacesFrames.INVITED -> {
                decode(InvitedFrame.serializer(), frame)?.let {
                    spaceMessage(
                        "Circaso",
                        "${it.inviterName} invited you to ${it.spaceName}",
                        "space.invited",
                        it.spaceId.toString(),
                    )
                }
            }

            SpacesFrames.REQUEST_NEW -> {
                decode(RequestNewFrame.serializer(), frame)?.let {
                    spaceMessage(
                        it.spaceName,
                        "${it.name} asked to join ${it.spaceName}",
                        "space.request",
                        it.spaceId.toString(),
                    )
                }
            }

            SpacesFrames.MEMBERSHIP_UPDATED -> {
                decode(MembershipUpdatedFrame.serializer(), frame)?.let(::membershipPush)
            }

            SpacesFrames.PRICE_CHANGED -> {
                decode(PriceChangedFrame.serializer(), frame)?.let {
                    val text = "${it.spaceName}'s price changes to ${it.price.amount} USDC from your next period"
                    spaceMessage(it.spaceName, text, "space.price", it.spaceId.toString())
                }
            }

            SpacesFrames.REPORT_RESOLVED -> {
                decode(ReportResolvedFrame.serializer(), frame)?.let {
                    val text = "Thanks for your report. ${it.spaceName}'s moderators looked at it"
                    spaceMessage("Circaso", text, "space.report", it.spaceId.toString())
                }
            }

            else -> {
                null
            }
        }

    private fun membershipPush(frame: MembershipUpdatedFrame): PushMessage? {
        val space = frame.spaceName
        val date = frame.until?.let(::shortDate)
        val (kind, text) =
            when (frame.reason) {
                "JOINED" -> {
                    "space.joined" to "You're in $space"
                }

                "RENEWED" -> {
                    "space.joined" to "Your $space membership is renewed"
                }

                "RENEWAL_DUE" -> {
                    "space.renewal" to
                        "Your $space membership ends${date?.let { " on $it" }.orEmpty()}. Renew"
                }

                "GRACE_STARTED" -> {
                    "space.grace" to
                        "Your $space membership ended. You can still take part${date?.let { " until $it" }.orEmpty()}"
                }

                "ENDED" -> {
                    "space.ended" to "Your $space membership has ended"
                }

                "ROLE_CHANGED" -> {
                    when (frame.role) {
                        "ADMIN" -> "space.role" to "You're now an admin of $space"
                        "MODERATOR" -> "space.role" to "You're now a moderator of $space"
                        else -> return null
                    }
                }

                "MUTED" -> {
                    "space.moderation" to "An admin muted you in $space"
                }

                "REMOVED" -> {
                    "space.moderation" to "You were removed from $space"
                }

                "BANNED" -> {
                    "space.moderation" to "You can't take part in $space any more"
                }

                else -> {
                    return null
                }
            }
        return spaceMessage(space, text, kind, frame.spaceId.toString())
    }

    private fun spaceMessage(
        title: String,
        body: String,
        kind: String,
        spaceId: String,
    ) = PushMessage(title, body, PushPayload(kind = kind, spaceId = spaceId))

    private fun mediaWord(kind: String?): String =
        when (kind) {
            "VIDEO" -> "Video"
            "VOICE" -> "Voice note"
            else -> "Photo"
        }

    /** "4 Dec", in UTC: the app words exact times itself. */
    private fun shortDate(iso: String): String? = runCatching { DATE.format(java.time.Instant.parse(iso)) }.getOrNull()

    /**
     * Only when the sender marked it `pushable`; a frame without the field wakes nobody (Messaging → Frame data), so
     * sender keys and control messages never do. Data-only (decision 2026-10-25): the app fetches the message from
     * the inbox, decrypts it and words the notification itself; the text here shows only if it can't.
     */
    private fun newMessagePush(frame: MessageNewFrame): PushMessage? {
        if (frame.keyRequest) return metaKeyRequestPush(frame)
        if (!frame.pushable) return null
        // The sender, the time and the ciphertext too (2026-11-13), for iOS's notification extension to open; the
        // ciphertext only when the push stays inside APNs' and FCM's 4 KB.
        val ids =
            PushPayload(
                chatId = frame.chatId.toString(),
                messageId = frame.messageId.toString(),
                senderId = frame.senderId.toString(),
                sentAt = frame.sentAt.toString(),
                ciphertext = frame.ciphertext?.takeIf { it.length <= PUSH_CIPHERTEXT_MAX_CHARS },
            )
        return PushMessage("Circaso", NEW_MESSAGE, ids, dataOnly = true)
    }

    /**
     * Silent (2026-11-09): a member's new phone can't read the group's name and photo and asked for the group's
     * metadata key in a sender-key copy. The phone pulls its inbox and answers (with the key, or that it has none),
     * showing nothing. Without it the request waited until the member opened Circaso, and the new phone showed the
     * group as "Group" with no photo. Lives an hour, like the moments key request: the asker asks again after that.
     */
    private fun metaKeyRequestPush(frame: MessageNewFrame): PushMessage =
        PushMessage(
            "Circaso",
            "",
            PushPayload(
                kind = META_KEY_REQUESTED_KIND,
                chatId = frame.chatId.toString(),
                userId = frame.senderId.toString(),
            ),
            silent = true,
            ttlSeconds = KEY_REQUEST_TTL_SECONDS,
        )

    /**
     * Only the people added are woken (`userIds` in the frame, one frame per action, decision 2026-10-26); the other
     * members just see it next time.
     */
    private fun addedToGroupPush(frame: MemberAddedFrame, recipient: UserId): PushMessage? {
        // Someone who accepted an invite (2026-11-09) is the one who acted: nothing to wake them for.
        if (frame.joined || recipient !in frame.userIds) return null
        // Never the group name, which is sealed: the push is data-only and the phone words it from the sealed name.
        val ids = PushPayload(chatId = frame.chatId.toString())
        return PushMessage("Circaso", "You were added to a group", ids, dataOnly = true)
    }

    /**
     * An invite to a group (2026-11-09), to the person invited. Data-only, as for a group add: the group's name is
     * sealed, so the phone loads its invites and words it "Amina invited you to Book club" from the inviter's sealed
     * key; the text here is the fallback for a phone that can't.
     */
    private fun invitePush(frame: InviteReceivedFrame): PushMessage {
        val ids = PushPayload(kind = INVITE_KIND, chatId = frame.chatId.toString(), userId = frame.byUserId.toString())
        return PushMessage("Circaso", "${frame.byName} invited you to a group", ids, dataOnly = true)
    }

    /**
     * The sender hears only about the end of a payment (Wallet → Realtime frames); a push never shows an amount on
     * the lock screen.
     */
    // The admins still to decide hear of a pending request; the requester hears the outcome. Never an amount.
    // A group without a target has no goal name (decision 2026-11-03): the push says "the group wallet". The wallet's
    // signer hears when a payout is approved, since they are the one who pays it.
    private fun requestPush(frame: RequestUpdatedFrame, recipient: UserId): PushMessage? {
        val title = frame.goalName.ifBlank { "Circaso" }
        val from = frame.goalName.ifBlank { "the group wallet" }

        // Data-only with ids (2026-11-06): the phone names the group and the amount in the person's currency, and a
        // tap opens the group chat. `kind` says which side of the request this reader is on.
        fun push(state: String, body: String) =
            PushMessage(
                title,
                body,
                PushPayload(
                    kind = "$REQUEST_KIND.$state",
                    chatId = frame.chatId.toString(),
                    requestId = frame.requestId.toString(),
                ),
                dataOnly = true,
            )
        return when (frame.state) {
            "PENDING" -> {
                if (recipient in frame.waitingOn) {
                    push("pending", "${frame.requesterName} needs your approval to pay from $from")
                } else {
                    null
                }
            }

            "APPROVED" -> {
                when (recipient) {
                    frame.requestedBy -> push("approved", "Your request was approved")
                    frame.signerId -> push("payable", "A payout from $from was approved. It's ready for you to pay")
                    else -> null
                }
            }

            "DECLINED" -> {
                if (recipient == frame.requestedBy) push("declined", "Your request was declined") else null
            }

            "PAID" -> {
                if (recipient == frame.requestedBy) push("paid", "Your request was paid") else null
            }

            else -> {
                null
            }
        }
    }

    /**
     * Only a frame with a reaction, which status sends when one is added or changed. Data-only with the reactor's id,
     * the moment and the emoji (2026-11-14): the phone names them as it knows them (a saved name first), shows their
     * photo as a chat message does, gathers one moment's reactions in one notification and says only "Someone
     * reacted to your moment" with Notification privacy on. The text here is the fallback for a phone that can't.
     */
    private fun reactionPush(frame: MomentViewedFrame): PushMessage? {
        val reaction = frame.reaction ?: return null
        return PushMessage(
            "Circaso",
            "${frame.viewerName ?: "Someone"} reacted $reaction to your moment",
            PushPayload(
                kind = MOMENT_LOVED_KIND,
                userId = frame.viewerId.toString(),
                momentId = frame.momentId.toString(),
                reaction = reaction,
            ),
            dataOnly = true,
        )
    }

    /**
     * Silent: the phone seals fresh copies of my moments for [MomentKeyRequestedFrame.requesterId] and sends them
     * (ST10), showing nothing. Lives an hour: after that the requester's phone has asked again or replay brings it.
     */
    private fun keyRequestPush(frame: MomentKeyRequestedFrame): PushMessage =
        PushMessage(
            "Circaso",
            "",
            PushPayload(kind = MOMENT_KEYS_REQUESTED_KIND, userId = frame.requesterId.toString()),
            silent = true,
            ttlSeconds = KEY_REQUEST_TTL_SECONDS,
        )

    /**
     * Data-only and high priority with a short life, so the app wakes and shows its incoming-call screen (Android's
     * full-screen intent, CallKit on iOS); the text shows only if it can't.
     */
    private fun ringingPush(frame: CallRingingFrame): PushMessage {
        val ids =
            PushPayload(
                chatId = frame.chatId.toString(),
                callId = frame.callId.toString(),
                kind = RINGING_KIND,
                callerName = frame.callerName,
                callKind = frame.kind,
            )
        val what = if (frame.kind == "VIDEO") "video call" else "call"
        return PushMessage(
            "Incoming $what",
            "${frame.callerName} is calling",
            ids,
            dataOnly = true,
            ttlSeconds = RING_TTL_SECONDS,
        )
    }

    /**
     * A call that ended while still ringing someone: nobody answered (`MISSED`, an alert "Missed call from …"), or
     * the caller hung up first (`CANCELLED`, data-only, so the phone stops ringing and words the missed call itself).
     * Nobody else is pushed when a call ends; whoever was in it had a socket.
     */
    private fun endedCallPush(frame: CallSnapshot, recipient: UserId): PushMessage? {
        if (recipient == frame.startedBy) return null
        val me = frame.participants.firstOrNull { it.userId == recipient } ?: return null
        if (me.state != "MISSED") return null
        val caller = frame.participants.firstOrNull { it.userId == frame.startedBy }?.displayName ?: "Someone"
        val text = "Missed call from $caller"
        // The caller's id too (2026-11-14): the phone shows their photo and the name it knows them by.
        val ids =
            PushPayload(
                chatId = frame.chatId.toString(),
                callId = frame.callId.toString(),
                userId = frame.startedBy.toString(),
            )
        return when (frame.endReason) {
            // Data-only (2026-11-06): the phone words it itself, so Notification privacy can say just "Missed call".
            "MISSED" -> PushMessage("Missed call", text, ids.copy(kind = "call.missed"), dataOnly = true)

            "CANCELLED" -> PushMessage("Missed call", text, ids.copy(kind = "call.ended"), dataOnly = true)

            else -> null
        }
    }

    private fun rampOrderPush(frame: OrderUpdatedFrame): PushMessage? {
        val ids = PushPayload(kind = RAMP_ORDER_KIND, orderId = frame.orderId.toString())
        if (frame.direction == "OFF_RAMP") return rampSalePush(frame, ids)
        if (frame.route == OrderUpdatedFrame.PARTNER) return rampPartnerPurchasePush(frame, ids)
        return when (frame.state) {
            "COMPLETED" -> PushMessage("Circaso", "Your USDC has arrived", ids)
            "FAILED", "EXPIRED" -> PushMessage("Circaso", "Your top-up didn't go through", ids)
            else -> null
        }
    }

    /**
     * A purchase through a payment partner (2027-01-01). `COMPLETED` pushes nothing: the payment that reached the
     * wallet does. One that ended unpaid never says that nothing was taken, since the partner may still find a payment.
     */
    private fun rampPartnerPurchasePush(frame: OrderUpdatedFrame, ids: PushPayload): PushMessage? {
        if (frame.reminder == OrderUpdatedFrame.DID_YOU_PAY) {
            return PushMessage("Circaso", "Did you pay? Open Circaso to finish your top-up.", ids)
        }
        return when (frame.state) {
            "FAILED", "EXPIRED" -> {
                PushMessage("Circaso", "Your top-up wasn't completed. Open Circaso to see what happened.", ids)
            }

            "REFUNDING" -> {
                PushMessage("Circaso", "Your USDC couldn't be sent. Your M-Pesa payment is on its way back.", ids)
            }

            "REFUNDED" -> {
                PushMessage("Circaso", "Your M-Pesa payment has been sent back", ids)
            }

            else -> {
                null
            }
        }
    }

    /**
     * A sale (2026-11-23): the shillings were paid, the USDC is on its way back or back, and a sale the user never sent
     * the USDC for ran out of time. Never an amount or a number on the lock screen.
     */
    private fun rampSalePush(frame: OrderUpdatedFrame, ids: PushPayload): PushMessage? =
        when (frame.state) {
            "COMPLETED" -> PushMessage("Circaso", "Your M-Pesa payment has been sent", ids)
            "REFUNDING" -> PushMessage("Circaso", "We couldn't pay you out. Your USDC is on its way back.", ids)
            "REFUNDED" -> PushMessage("Circaso", "Your USDC is back in your wallet", ids)
            "EXPIRED" -> PushMessage("Circaso", "Your sale timed out before your USDC arrived", ids)
            else -> null
        }

    /**
     * Identity verification's final outcomes, and the two that need the person back: approved, declined, asked to
     * redo a step, and a document that has expired. Never the reason: the app words that once it is open. A check
     * still running, in review or simply left unfinished pushes nothing.
     */
    private fun rampKycPush(frame: KycUpdatedFrame): PushMessage? {
        val ids = PushPayload(kind = RAMP_KYC_KIND, network = frame.network)
        val text =
            when {
                frame.status == "VERIFIED" -> {
                    "You're verified. You can add money now."
                }

                frame.status == "DECLINED" -> {
                    "We couldn't verify your identity yet. Open Circaso to see what to do next."
                }

                frame.status == "PENDING" && frame.reason == "resubmission_requested" -> {
                    "We need one more thing to finish verifying you. Open Circaso to continue."
                }

                frame.status == "EXPIRED" && frame.reason == "document_expired" -> {
                    "Your ID has expired. Open Circaso to verify again."
                }

                else -> {
                    return null
                }
            }
        return PushMessage("Circaso", text, ids)
    }

    private fun transferPush(frame: TransferUpdatedFrame): PushMessage? =
        when (frame.state) {
            "CONFIRMED" -> PushMessage("Circaso", "Payment sent", transferIds(frame))
            "FAILED" -> PushMessage("Circaso", "Payment failed", transferIds(frame))
            else -> null
        }

    /** A tap on "Payment sent" or "Payment failed" opens that payment (2026-11-06). */
    private fun transferIds(frame: TransferUpdatedFrame) =
        PushPayload(
            kind = "transfer.updated",
            transferId = frame.transferId.toString(),
            walletId = frame.walletId?.toString(),
            network = frame.network,
        )

    private fun sentAt(envelope: RealtimeEnvelope): Instant? =
        if (envelope.module == "messaging" && envelope.type == MessageNewFrame.TYPE) {
            decode(MessageNewFrame.serializer(), envelope)?.sentAt
        } else {
            null
        }

    /** A frame's `data` as its class, from the module's `api`; null (no push) when it doesn't decode. */
    private fun <T> decode(serializer: KSerializer<T>, frame: RealtimeEnvelope): T? =
        runCatching { frame.decodeData(serializer) }.getOrNull()
}

/** A ramp order ended (`ramp` / `order.updated`): arrived, or didn't go through. A tap opens the order. */
private const val RAMP_ORDER_KIND = "ramp.order"

/** Identity verification for the ramp moved (`ramp` / `kyc.updated`). A tap opens Add money, which reads R1. */
private const val RAMP_KYC_KIND = "ramp.kyc"

/** An incoming call's push; to an iPhone with a PushKit token it goes through APNs as a VoIP push. */
private const val RINGING_KIND = "call.ringing"

/** The one push that says Asha is back after maintenance; the app opens Asha for any `asha*` kind. */
private const val ASHA_BACK_TITLE = "Asha is back"
private const val ASHA_BACK_BODY = "Ask me anything."
private const val ASHA_BACK_KIND = "asha.back"

/** What wakes the app for money received, and the sound it ships for it. */
private const val PAYMENT_RECEIVED_KIND = "payment.received"

/** A member put money into a group (chama `contribution.added`). */
private const val CONTRIBUTION_KIND = "chama.contribution"

/** A group payout request moved: `chama.request.pending|approved|payable|declined|paid`. */
private const val REQUEST_KIND = "chama.request"

/**
 * A reaction on my moment (the kind is still named for the first, a heart): `userId` who reacted, `momentId`, `reaction`
 * the emoji; the app opens my moment.
 */
private const val MOMENT_LOVED_KIND = "moment.loved"

/** Someone's new phone asked for keys to my moments: a silent push, `userId` the requester. */
private const val MOMENT_KEYS_REQUESTED_KIND = "moment.keys_requested"
private const val KEY_REQUEST_TTL_SECONDS = 3_600L

/** A member's new phone asked for a group's metadata key: a silent push, `chatId` and `userId` the asker. */
private const val META_KEY_REQUESTED_KIND = "chat.meta_key_requested"

/** An invite to a group (2026-11-09): `chatId`, `userId` the inviter; the phone names the group from its invite. */
private const val INVITE_KIND = "chat.invite"
private const val MONEY_SOUND = "money_received.wav"

/** A space post's push shows at most this much of its text. */
private const val POST_PREVIEW = 80

private val DATE: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter
        .ofPattern("d MMM", java.util.Locale.ENGLISH)
        .withZone(java.time.ZoneOffset.UTC)

package com.circaso.identity

import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.DeviceRemoved
import com.circaso.identity.api.SessionReplaced
import com.circaso.identity.api.SignedOut
import com.circaso.identity.domain.errors.IdentityError
import com.circaso.identity.domain.models.DeviceProof
import com.circaso.identity.domain.models.DeviceStatus
import com.circaso.identity.domain.models.NextStep
import com.circaso.identity.domain.models.RefreshCommand
import com.circaso.identity.domain.models.RefreshedSession
import com.circaso.identity.domain.models.RegisterDeviceCommand
import com.circaso.identity.domain.models.SignInCommand
import com.circaso.identity.domain.models.StartPhoneCommand
import com.circaso.identity.domain.models.VerifyCarrierCommand
import com.circaso.identity.domain.models.VerifyCodeCommand
import com.circaso.identity.domain.ports.AttestationMode
import com.circaso.identity.domain.support.DeviceProofs
import com.circaso.integrations.api.EmailTemplate
import com.circaso.integrations.api.SocialProvider
import com.circaso.shared.CircasoJson
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.Scope
import com.circaso.shared.decode
import com.circaso.web.DefaultResponse
import com.circaso.web.toDefaultResponse
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignInFlowTest {
    private val number = "+254712345678"

    private fun phone(raw: String = number) = PhoneNumber.parse(raw)!!

    private fun <T> Resource<T>.data(): T = (this as Resource.Success).data

    private fun Resource<*>.errorCode(): String = (this as Resource.Error).error.code

    @Test
    fun `sign-up from Google to an active account with a session and an agent token`() =
        runTest {
            val h = Harness()
            val phone = Phone()

            val first = h.signIn("amina", phone)
            assertEquals(NextStep.VERIFY_PHONE, first.next)
            assertEquals("onboarding", first.session.scope)
            val onboarding = h.principalOf(first.session.accessToken)
            assertEquals(Scope.ONBOARDING, onboarding.scope)

            val started = h.startPhone(StartPhoneCommand(onboarding, phone())).data()
            assertTrue(
                h.sms.texts
                    .last()
                    .startsWith("Your Circaso code is"),
            )
            val verified = h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, h.sms.lastCode())).data()
            assertEquals(NextStep.REGISTER_DEVICE, verified.next)
            assertEquals(phone().masked(), verified.maskedPhone)

            val registered = h.register(onboarding, phone)
            assertEquals(AccountStatus.ACTIVE, registered.account.status)
            assertEquals(Scope.APP, h.principalOf(registered.session.accessToken).scope)
            assertEquals(Scope.AGENT, h.principalOf(registered.agentSession.accessToken).scope)
            assertNotNull(registered.session.refreshToken)
            assertEquals(null, registered.agentSession.refreshToken, "the agent token has no refresh token of its own")
            assertEquals(listOf("identity.AccountActivated"), h.store.eventTypes())
            assertEquals("Test amina", h.cache.hints(registered.account.userId)?.displayName)
            assertEquals(
                listOf(EmailTemplate.WELCOME),
                h.email.sent.toList(),
                "a welcome email, once",
            )
            assertEquals(
                listOf("welcome-${registered.account.userId}"),
                h.email.keys.toList(),
                "keyed by the account so a retry cannot send it twice",
            )
        }

    @Test
    fun `no welcome email for someone who has no email address, and none when signing back in`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val registered = h.signUp("noemail", phone, number, email = null)
            assertTrue(h.email.sent.isEmpty(), "no address, so nothing is sent")

            val h2 = Harness()
            val phone2 = Phone()
            val account = h2.signUp("amina", phone2, number)
            h2.signOut(h2.principalOf(account.session.accessToken))
            h2.signIn("amina", phone2, proofFor = phone2)
            assertEquals(
                1,
                h2.email.sent.count {
                    it == EmailTemplate.WELCOME
                },
                "signing back in does not welcome again",
            )
            assertNotNull(registered)
        }

    @Test
    fun `the same phone signing back in goes straight to home`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val registered = h.signUp("amina", phone, number)
            h.signOut(h.principalOf(registered.session.accessToken))

            val again = h.signIn("amina", phone, proofFor = phone)
            assertEquals(NextStep.DONE, again.next)
            assertEquals("app", again.session.scope)
            assertNotNull(again.session.refreshToken)
            assertNotNull(again.agentSession)
        }

    @Test
    fun `a proof from another key is not enough and the user verifies the number again`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            h.signUp("amina", phone, number)

            val forged = h.signIn("amina", phone, proofFor = Phone())
            assertEquals(NextStep.REVERIFY_PHONE, forged.next)
            assertEquals("onboarding", forged.session.scope)
            assertEquals(phone().masked(), forged.maskedPhone)
        }

    @Test
    fun `a sign-out revokes the session on the deny-list`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val registered = h.signUp("amina", phone, number)
            val principal = h.principalOf(registered.session.accessToken)

            h.signOut(principal)

            assertEquals("identity.session_revoked", h.verifyToken(registered.session.accessToken).errorCode())
        }

    @Test
    fun `the gateway's work sent alongside the deny-list lookup runs for a good signature, not a bad one`() =
        runTest {
            val h = Harness()
            val registered = h.signUp("amina", Phone(), number)
            val token = registered.session.accessToken

            val (good, ranFor) = h.verifyTokenAlongside(token) { it.userId }
            assertEquals(h.principalOf(token).userId, (good as Resource.Success).data.userId)
            assertEquals(good.data.userId, ranFor)

            val (bad, ranForBad) = h.verifyTokenAlongside("nonsense") { it.userId }
            assertEquals("auth.token_invalid", bad.errorCode())
            assertEquals(null, ranForBad, "nothing runs for a token that isn't ours")

            h.signOut(h.principalOf(token))
            val (revoked, ranForRevoked) = h.verifyTokenAlongside(token) { "counted" }
            assertEquals("identity.session_revoked", revoked.errorCode())
            assertEquals("counted", ranForRevoked, "handed back so the gateway can undo it")
        }

    @Test
    fun `a sign-out tells the gateway which session ended, once`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val registered = h.signUp("amina", phone, number)
            val principal = h.principalOf(registered.session.accessToken)

            h.signOut(principal)
            h.signOut(principal)

            val signedOut = h.store.events.filter { it.type == SignedOut.TYPE }
            assertEquals(1, signedOut.size, "a session that already ended is not announced again")
            assertEquals(SignedOut(principal.userId, principal.sessionId), signedOut.single().decode<SignedOut>())
        }

    @Test
    fun `signing in again on the same phone tells the gateway once which session it replaced`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val old = h.principalOf(h.signUp("amina", phone, number).session.accessToken)
            assertTrue(h.store.events.none { it.type == SessionReplaced.TYPE }, "a first session replaces none")

            val again = h.signIn("amina", phone, proofFor = phone)
            assertEquals(NextStep.DONE, again.next)

            val replaced =
                h.store.events
                    .single { it.type == SessionReplaced.TYPE }
                    .decode<SessionReplaced>()
            assertEquals(SessionReplaced(old.userId, old.sessionId), replaced, "the old one, never the new")
            assertTrue(h.store.events.none { it.type == SignedOut.TYPE }, "the person isn't signed out")

            h.signOut(h.principalOf(again.session.accessToken))
            h.signIn("amina", phone, proofFor = phone)
            assertEquals(1, h.store.events.count { it.type == SessionReplaced.TYPE }, "that one had ended already")
        }

    @Test
    fun `registering the same phone again replaces its session too`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val old = h.principalOf(h.signUp("amina", phone, number).session.accessToken)

            h.signUp("amina", phone, number)

            val replaced =
                h.store.events
                    .single { it.type == SessionReplaced.TYPE }
                    .decode<SessionReplaced>()
            assertEquals(old.sessionId, replaced.sessionId)
        }

    @Test
    fun `removing the phone ends its session's socket, but not like a sign-out`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val removed = h.principalOf(h.signUp("amina", phone, number).session.accessToken)
            h.removeDevice(removed).data()
            val ended =
                h.store.events
                    .single { it.type == DeviceRemoved.TYPE }
                    .decode<DeviceRemoved>()
            assertEquals(DeviceRemoved(removed.userId, removed.sessionId), ended)
            assertTrue(h.store.events.none { it.type == SignedOut.TYPE }, "the phone asked for it: it isn't told")
        }

    @Test
    fun `using an old refresh token ends the session's socket like a sign-out`() =
        runTest {
            val phone = Phone()
            val copied = Harness()
            val session = copied.signUp("amina", phone, number).session
            val sessionId = copied.principalOf(session.accessToken).sessionId
            val refresh = session.refreshToken!!

            suspend fun use(token: String): Resource<RefreshedSession> {
                val stamp = DeviceProof(Instant.now(), ByteArray(0))
                val proof = DeviceProof(stamp.timestamp, phone.sign(DeviceProofs.refreshPayload(token, stamp)))
                return copied.refresh(RefreshCommand(token, phone.deviceId, proof))
            }
            val newer = use(refresh).data().session.refreshToken!!
            use(newer)
            assertTrue(copied.store.events.none { it.type == SignedOut.TYPE }, "a refresh keeps the session")
            use(refresh)
            use(refresh)
            val ended =
                copied.store.events
                    .single { it.type == SignedOut.TYPE }
                    .decode<SignedOut>()
            assertEquals(sessionId, ended.sessionId)
        }

    @Test
    fun `refresh rotates the token pair and an old refresh token ends the session`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val registered = h.signUp("amina", phone, number)
            val oldRefresh = registered.session.refreshToken!!

            fun command(refresh: String): RefreshCommand {
                val proof =
                    DeviceProof(Instant.now(), ByteArray(0)).let {
                        DeviceProof(it.timestamp, phone.sign(DeviceProofs.refreshPayload(refresh, it)))
                    }
                return RefreshCommand(refresh, phone.deviceId, proof)
            }

            val rotated = h.refresh(command(oldRefresh)).data()
            assertNotEquals(oldRefresh, rotated.session.refreshToken)
            assertEquals(Scope.AGENT, h.principalOf(rotated.agentSession.accessToken).scope)

            // The first token after the second was used: someone holds a copy, so the whole session ends, the newest
            // token included. (The first alone may come back for a while: `LostRefreshAnswerTest`.)
            val newest = h.refresh(command(rotated.session.refreshToken!!)).data()
            assertEquals("identity.session_revoked", h.refresh(command(oldRefresh)).errorCode())
            assertEquals("identity.session_revoked", h.refresh(command(newest.session.refreshToken!!)).errorCode())
        }

    @Test
    fun `a refresh with a bad signature is refused`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val registered = h.signUp("amina", phone, number)
            val refresh = registered.session.refreshToken!!
            val stamp = Instant.now()
            val forged =
                DeviceProof(stamp, Phone().sign(DeviceProofs.refreshPayload(refresh, DeviceProof(stamp, ByteArray(0)))))

            assertEquals(
                "identity.device_proof_invalid",
                h.refresh(RefreshCommand(refresh, phone.deviceId, forged)).errorCode(),
            )
        }

    @Test
    fun `a new phone verifies the same number, replaces the old phone and ends its session`() =
        runTest {
            val h = Harness()
            val old = Phone("Tecno")
            val registered = h.signUp("amina", old, number)
            val oldSession = h.principalOf(registered.session.accessToken).sessionId

            val fresh = Phone("Samsung")
            val signIn = h.signIn("amina", fresh)
            assertEquals(NextStep.REVERIFY_PHONE, signIn.next)
            val onboarding = h.principalOf(signIn.session.accessToken)
            val started = h.startPhone(StartPhoneCommand(onboarding, phone())).data()
            h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, h.sms.lastCode())).data()

            val replaced = h.register(onboarding, fresh)
            assertEquals("Tecno", replaced.replacedDevice?.model)
            assertEquals(DeviceStatus.REPLACED, h.store.devices[registered.account.userId to old.deviceId]?.status)
            assertEquals(fresh.deviceId, h.store.accounts[registered.account.userId]?.activeDeviceId)
            assertTrue(h.cache.isRevoked(oldSession), "the old phone's access tokens go on the deny-list")
            assertTrue("identity.DeviceReplaced" in h.store.eventTypes())
            assertTrue(h.email.sent.isNotEmpty(), "the owner is told by email")
        }

    @Test
    fun `a new phone cannot verify a different number`() =
        runTest {
            val h = Harness()
            h.signUp("amina", Phone(), number)
            val fresh = Phone()
            val onboarding = h.principalOf(h.signIn("amina", fresh).session.accessToken)

            assertEquals(
                "identity.phone_mismatch",
                h.startPhone(StartPhoneCommand(onboarding, phone("+254733000111"))).errorCode(),
            )
        }

    @Test
    fun `signing in to a deleted account says whose it was, to its own login only, and nothing else`() =
        runTest {
            val h = Harness()
            val amina = Phone()
            val own = h.signUp("amina", amina, number)
            h.signUp("brian", Phone(), "+254733000111")
            h.delete(h.principalOf(own.session.accessToken)).data()

            // On a phone that never held the account, without its device proof: the login alone proves whose it is.
            val refused = h.signInWithProvider(h.command("dev:amina:amina@example.com:Amina", Phone()))
            val envelope = (refused as Resource.Error).error.toDefaultResponse<Unit>()
            val json = CircasoJson.encodeToString(DefaultResponse.serializer(Unit.serializer()), envelope)
            assertEquals(
                """{"httpStatusCode":404,"status":false,"message":"This account was deleted.",""" +
                    """"code":"identity.account_deleted","details":{"retryAfterSeconds":null,"fields":[],""" +
                    """"userId":"${own.account.userId}"},"requestId":null,"data":null}""",
                json,
            )

            val unproven = h.signInWithProvider(h.command("forged:amina", amina))
            assertEquals("identity.provider_token_invalid", unproven.errorCode())
            assertNull((unproven as Resource.Error).error.details)
            assertEquals(NextStep.VERIFY_PHONE, h.signIn("stranger", amina).next, "another login learns nothing")
        }

    @Test
    fun `a sign-in refused for another reason names no account`() =
        runTest {
            for (status in listOf(AccountStatus.SUSPENDED, AccountStatus.BLOCKED, AccountStatus.RECOVERY_PENDING)) {
                val h = Harness()
                val phone = Phone()
                val account = h.signUp("amina", phone, number).account
                h.store.accounts[account.userId] =
                    h.store.accounts
                        .getValue(account.userId)
                        .copy(status = status)

                val refused = h.signInWithProvider(h.command("dev:amina:amina@example.com:Amina", phone))
                assertNull((refused as Resource.Error).error.details, "$status")
            }
        }

    @Test
    fun `registering a phone on a deleted account names no account`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val account = h.signUp("amina", phone, number).account
            val onboarding = h.principalOf(h.signIn("amina", phone).session.accessToken)
            h.delete(onboarding).data()

            val command =
                RegisterDeviceCommand(
                    onboarding,
                    phone.deviceId,
                    phone.publicKey,
                    "ES256",
                    null,
                    null,
                    "android",
                    "Pixel",
                    "1.0.0",
                )
            val refused = h.registerDevice(command)
            assertEquals("identity.account_deleted", refused.errorCode(), "${account.status}")
            assertNull((refused as Resource.Error).error.details)
        }

    private suspend fun Harness.command(idToken: String, phone: Phone) =
        SignInCommand(SocialProvider.GOOGLE, idToken, nonce(), null, phone.info(), null)

    @Test
    fun `one number belongs to one account`() =
        runTest {
            val h = Harness()
            h.signUp("amina", Phone(), number)

            val other = Phone()
            val onboarding = h.principalOf(h.signIn("brian", other).session.accessToken)
            val started = h.startPhone(StartPhoneCommand(onboarding, phone())).data()
            val result = h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, h.sms.lastCode()))

            assertEquals("identity.phone_taken", result.errorCode())
            assertTrue(
                h.cache.otp(started.verificationId)?.proven == true,
                "the SIM is proven, which a phone release builds on",
            )
        }

    @Test
    fun `five wrong codes lock the account and the right code no longer works`() =
        runTest {
            val h = Harness()
            val onboarding = h.principalOf(h.signIn("amina", Phone()).session.accessToken)
            val started = h.startPhone(StartPhoneCommand(onboarding, phone())).data()

            repeat(4) {
                assertEquals(
                    "identity.code_invalid",
                    h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, "000000")).errorCode(),
                )
            }
            assertEquals(
                "identity.code_locked",
                h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, "000000")).errorCode(),
            )
            assertEquals(
                "identity.code_locked",
                h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, h.sms.lastCode())).errorCode(),
            )
        }

    @Test
    fun `an SMS provider outage answers identity sms_unavailable and leaves no code behind`() =
        runTest {
            val h = Harness()
            val onboarding = h.principalOf(h.signIn("amina", Phone()).session.accessToken)
            h.sms.down = true

            assertEquals("identity.sms_unavailable", h.startPhone(StartPhoneCommand(onboarding, phone())).errorCode())
            assertTrue(h.cache.otps.isEmpty())
        }

    @Test
    fun `the carrier path verifies without an SMS`() =
        runTest {
            val h = Harness()
            val onboarding = h.principalOf(h.signIn("amina", Phone()).session.accessToken)

            val verified = h.verifyCarrier(VerifyCarrierCommand(onboarding, number)).data()
            assertEquals(NextStep.REGISTER_DEVICE, verified.next)
            assertTrue(h.sms.texts.isEmpty())
        }

    @Test
    fun `a nonce works once`() =
        runTest {
            val h = Harness()
            val nonce = h.nonce()
            assertTrue(h.cache.consumeNonce(nonce))
            assertTrue(!h.cache.consumeNonce(nonce))
        }

    @Test
    fun `production attestation that fails blocks the device and no session is issued`() =
        runTest {
            val h = Harness(attestation = AttestationMode.ENFORCE, attested = false)
            val phone = Phone()
            val onboarding = h.principalOf(h.signIn("amina", phone).session.accessToken)
            val started = h.startPhone(StartPhoneCommand(onboarding, phone())).data()
            h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, h.sms.lastCode()))

            val result =
                h.registerDevice(
                    RegisterDeviceCommand(
                        onboarding,
                        phone.deviceId,
                        phone.publicKey,
                        "ES256",
                        null,
                        null,
                        "android",
                        "Pixel",
                        "1.0.0",
                    ),
                )

            assertEquals("identity.device_attestation_failed", result.errorCode())
            assertTrue(h.store.sessions.isEmpty())
        }

    @Test
    fun `registering needs the number verified first`() =
        runTest {
            val h = Harness()
            val phone = Phone()
            val onboarding = h.principalOf(h.signIn("amina", phone).session.accessToken)

            val result =
                h.registerDevice(
                    RegisterDeviceCommand(
                        onboarding,
                        phone.deviceId,
                        phone.publicKey,
                        "ES256",
                        null,
                        null,
                        "android",
                        "Pixel",
                        "1.0.0",
                    ),
                )
            assertIs<Resource.Error>(result)
        }

    @Test
    fun `a sign-in account can be unlinked only while another stays`() =
        runTest {
            val h = Harness()
            val registered = h.signUp("amina", Phone(), number)
            val principal = h.principalOf(registered.session.accessToken)

            assertEquals(
                "identity.provider_last",
                h.unlink(principal, SocialProvider.GOOGLE).errorCode(),
            )
        }

    @Test
    fun `with a vendor that manages codes no text is sent by us, and the vendor's verdict decides`() =
        runTest {
            val vendor = FakeVendorVerification()
            val h = Harness(vendor = vendor)
            val onboarding = h.principalOf(h.signIn("amina", Phone()).session.accessToken)

            val started = h.startPhone(StartPhoneCommand(onboarding, phone())).data()
            assertEquals(1, vendor.started, "the vendor was asked to send the code")
            assertTrue(h.sms.texts.isEmpty(), "our own SMS sender is not used")

            val wrong = h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, "000000"))
            assertEquals("identity.code_invalid", wrong.errorCode())

            val right = h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, vendor.code)).data()
            assertEquals(NextStep.REGISTER_DEVICE, right.next)
        }

    @Test
    fun `five wrong codes still lock the account when the vendor checks them`() =
        runTest {
            val vendor = FakeVendorVerification()
            val h = Harness(vendor = vendor)
            val onboarding = h.principalOf(h.signIn("amina", Phone()).session.accessToken)
            val started = h.startPhone(StartPhoneCommand(onboarding, phone())).data()

            repeat(4) {
                assertEquals(
                    "identity.code_invalid",
                    h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, "111111")).errorCode(),
                )
            }
            assertEquals(
                "identity.code_locked",
                h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, "111111")).errorCode(),
            )
            assertEquals(
                "identity.code_locked",
                h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, vendor.code)).errorCode(),
                "even the right code, while locked",
            )
        }

    @Test
    fun `a code the vendor no longer has is expired, and a vendor outage is a sending failure`() =
        runTest {
            val vendor = FakeVendorVerification()
            val h = Harness(vendor = vendor)
            val onboarding = h.principalOf(h.signIn("amina", Phone()).session.accessToken)
            val started = h.startPhone(StartPhoneCommand(onboarding, phone())).data()
            vendor.expired = true
            assertEquals(
                "identity.code_expired",
                h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, vendor.code)).errorCode(),
            )

            vendor.down = true
            assertEquals("identity.sms_unavailable", h.startPhone(StartPhoneCommand(onboarding, phone())).errorCode())
        }
}

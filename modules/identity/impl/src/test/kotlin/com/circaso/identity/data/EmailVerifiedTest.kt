package com.circaso.identity.data

import com.circaso.identity.Harness
import com.circaso.identity.IdentityPorts
import com.circaso.identity.Phone
import com.circaso.identity.api.Principal
import com.circaso.identity.api.SignInEmail
import com.circaso.identity.data.PostgresIdentity.Companion.count
import com.circaso.identity.data.repositories.AccountAdminRepositoryImpl
import com.circaso.identity.data.repositories.ProviderRepositoryImpl
import com.circaso.identity.di.identityDatabaseSpec
import com.circaso.identity.domain.models.LinkProviderCommand
import com.circaso.identity.domain.models.NextStep
import com.circaso.identity.domain.models.RegisterDeviceCommand
import com.circaso.identity.domain.models.SignInResult
import com.circaso.identity.domain.models.StartPhoneCommand
import com.circaso.identity.domain.models.VerifyCodeCommand
import com.circaso.identity.domain.ports.AttestationMode
import com.circaso.identity.domain.repositories.ProviderRepository
import com.circaso.identity.domain.usecases.FindAccountsByEmail
import com.circaso.identity.domain.usecases.GetSignInEmail
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.integrations.api.SocialProvider
import com.circaso.shared.DomainException
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import com.circaso.shared.SharedError
import com.circaso.shared.UserId
import kotlinx.coroutines.runBlocking
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The email of a login and `provider_links.email_verified` (V12) through the real sign-in on PostgreSQL: the flag
 * always describes the stored email, only a verified email of a completed sign-in replaces it, and neither changes how
 * a sign-in ends.
 */
class EmailVerifiedTest {
    private val pg = PostgresIdentity()
    private val h = Harness(ports = pg.ports())
    private val phone = Phone()
    private val admin = AccountAdminRepositoryImpl(pg.database)
    private val getSignInEmail = GetSignInEmail(pg.accounts, pg.providers)

    @BeforeTest
    fun clean() = PostgresIdentity.reset()

    private suspend fun signUp(verified: Boolean = true, email: String? = STORED): UserId {
        h.social.emailVerified = verified
        h.signUp("amina", phone, NUMBER, email)
        return pg.providers.ownerOf(SocialProvider.GOOGLE, "amina")!!
    }

    /** Signs in again on the same phone; it must end in an app session whatever the provider says of the email. */
    private suspend fun signInAgain(verified: Boolean = true, email: String? = STORED) {
        h.social.emailVerified = verified
        assertEquals(NextStep.DONE, h.signIn("amina", phone, proofFor = phone, email = email).next)
    }

    private suspend fun emailOf(userId: UserId): String? =
        (getSignInEmail(userId) as Resource.Success<SignInEmail?>).data?.value

    private fun <T> Resource<T>.data(): T = (this as Resource.Success).data

    private fun execute(sql: String) =
        TestPostgres.superuser { connection -> connection.createStatement().use { it.execute(sql) } }

    @Test
    fun `a sign-up records what the provider said of the email`() =
        runBlocking<Unit> {
            assertEquals(STORED, emailOf(signUp(verified = true)))
            PostgresIdentity.reset()
            assertNull(emailOf(signUp(verified = false)))
        }

    @Test
    fun `an old row gives nothing until the next sign-in with a verified email`() =
        runBlocking<Unit> {
            val amina = signUp()
            execute("UPDATE identity.provider_links SET email_verified = DEFAULT")
            assertNull(emailOf(amina), "nobody recorded it yet")

            signInAgain(email = STORED.uppercase())

            assertEquals(STORED, emailOf(amina), "the same address in another case, handed out as it is stored")
        }

    @Test
    fun `verified turns to unverified, and back, with what the provider says`() =
        runBlocking<Unit> {
            val amina = signUp()

            signInAgain(verified = false)
            assertNull(emailOf(amina))

            signInAgain(verified = true)
            assertEquals(STORED, emailOf(amina))
        }

    @Test
    fun `a different verified email replaces the stored one, and only the email`() =
        runBlocking<Unit> {
            val amina = signUp(verified = false)
            val before = pg.providers.links(amina).single()

            signInAgain(verified = true, email = CHANGED)

            assertEquals(CHANGED, emailOf(amina))
            val after = pg.providers.links(amina).single()
            assertEquals(before.copy(email = CHANGED, emailVerified = true), after)
            assertEquals(listOf(amina), FindAccountsByEmail(admin)(CHANGED).data(), "staff find the new address")
            assertEquals(emptyList(), FindAccountsByEmail(admin)(STORED).data(), "and no longer the old one")
            assertEquals(0, count("SELECT count(*) FROM identity.outbox WHERE payload LIKE '%@example.com%'"))
            assertEquals(0, count("SELECT count(*) FROM identity.security_log WHERE detail LIKE '%@example.com%'"))
        }

    @Test
    fun `a different unverified email, or none, changes nothing`() =
        runBlocking<Unit> {
            for (verified in listOf(false, true)) {
                PostgresIdentity.reset()
                val amina = signUp(verified = verified)
                val before = pg.providers.links(amina)

                signInAgain(verified = false, email = CHANGED)
                signInAgain(verified = false, email = null)
                signInAgain(verified = true, email = null)

                assertEquals(before, pg.providers.links(amina), "stored as verified = $verified")
            }
        }

    @Test
    fun `an email that differs only in case is the stored one, kept as it is written`() =
        runBlocking<Unit> {
            val amina = signUp(verified = true)

            signInAgain(verified = true, email = STORED.uppercase())
            assertEquals(STORED, emailOf(amina))

            signInAgain(verified = false, email = STORED.uppercase())
            assertNull(emailOf(amina), "the same address, no longer verified")
        }

    @Test
    fun `a login stored without an email takes the first verified one`() =
        runBlocking<Unit> {
            val amina = signUp(verified = true, email = null)
            assertFalse(
                pg.providers
                    .links(amina)
                    .single()
                    .emailVerified,
                "there is no email to be verified",
            )

            signInAgain(verified = false)
            assertNull(
                pg.providers
                    .links(amina)
                    .single()
                    .email,
            )

            signInAgain(verified = true)
            assertEquals(STORED, emailOf(amina))
        }

    @Test
    fun `an Apple relay address replaces a real one, and the logins keep their order`() =
        runBlocking<Unit> {
            val amina = signUp(verified = false)
            val principal = h.principalOf(h.signIn("amina", phone, proofFor = phone).session.accessToken)
            h.social.emailVerified = true
            h.link(LinkProviderCommand(principal, SocialProvider.APPLE, "dev:apple-1:real@example.com", h.nonce()))
            assertEquals("real@example.com", emailOf(amina))

            h.signIn("apple-1", phone, proofFor = phone, email = RELAY, provider = SocialProvider.APPLE)
            assertEquals(RELAY, emailOf(amina))

            signInAgain(verified = true, email = CHANGED)
            assertEquals(CHANGED, emailOf(amina), "Google was linked first, so its email wins once it is verified")
            val inOrder = listOf(SocialProvider.GOOGLE, SocialProvider.APPLE)
            assertEquals(inOrder, pg.providers.links(amina).map { it.provider })
            assertEquals(inOrder, admin.links(setOf(amina)).getValue(amina).map { it.provider })
        }

    @Test
    fun `an email another account already has moves no login to another account`() =
        runBlocking<Unit> {
            val amina = signUp()
            val otherPhone = Phone()
            h.signUp("baraka", otherPhone, "+254712345679", CHANGED)
            val baraka = pg.providers.ownerOf(SocialProvider.GOOGLE, "baraka")!!

            val again = h.signIn("amina", phone, proofFor = phone, email = CHANGED)

            assertEquals(amina, h.principalOf(again.session.accessToken).userId)
            val other = h.signIn("baraka", otherPhone, proofFor = otherPhone, email = CHANGED)
            assertEquals(baraka, h.principalOf(other.session.accessToken).userId)
            assertEquals(CHANGED, emailOf(amina))
            assertEquals(CHANGED, emailOf(baraka))
            assertEquals(setOf(amina, baraka), FindAccountsByEmail(admin)(CHANGED).data().toSet())
            assertEquals(2, count("SELECT count(*) FROM identity.accounts"))
        }

    @Test
    fun `linking records it, linking the same login again refreshes it, and a replacement brings its own`() =
        runBlocking<Unit> {
            val amina = signUp(verified = false)
            val principal = h.principalOf(h.signIn("amina", phone, proofFor = phone).session.accessToken)

            suspend fun link(token: String, verified: Boolean) {
                h.social.emailVerified = verified
                val linked = h.link(LinkProviderCommand(principal, SocialProvider.APPLE, token, h.nonce()))
                assertTrue(linked is Resource.Success)
            }

            link("dev:apple-1:one@example.com", verified = false)
            assertNull(emailOf(amina))
            link("dev:apple-1:one@example.com", verified = true)
            assertEquals("one@example.com", emailOf(amina))
            link("dev:apple-2:two@example.com", verified = false)
            assertNull(emailOf(amina), "the old login's flag doesn't stay with the new email")
            link("dev:apple-3:three@example.com", verified = true)
            assertEquals("three@example.com", emailOf(amina))
            link("dev:apple-3:four@example.com", verified = true)
            assertEquals("four@example.com", emailOf(amina), "the same login with a new email, as after a sign-in")
        }

    @Test
    fun `a sign-in succeeds even when its email can't be written`() =
        runBlocking<Unit> {
            val amina = signUp(verified = false)
            execute(
                """
                CREATE FUNCTION public.refuse_flag() RETURNS trigger LANGUAGE plpgsql
                    AS ${'$'}${'$'} BEGIN RAISE EXCEPTION 'refused by the test'; END ${'$'}${'$'};
                CREATE TRIGGER refuse_flag BEFORE UPDATE ON identity.provider_links
                    FOR EACH ROW EXECUTE FUNCTION public.refuse_flag();
                """.trimIndent(),
            )
            try {
                signInAgain(verified = true)
                signInAgain(verified = true, email = CHANGED)
            } finally {
                execute("DROP FUNCTION public.refuse_flag() CASCADE")
            }

            assertNull(emailOf(amina), "not recorded")
            assertEquals(
                STORED,
                pg.providers
                    .links(amina)
                    .single()
                    .email,
            )
            signInAgain(verified = true, email = CHANGED)
            assertEquals(CHANGED, emailOf(amina), "the next sign-in records it")
        }

    @Test
    fun `a sign-in succeeds even when no connection comes free to write its email`() =
        runBlocking<Unit> {
            val amina = signUp(verified = false)
            for (operation in listOf("providers.refresh-email", "providers.replace-email")) {
                val fullPool = FullPoolAt(operation, pg.database)
                val starved = Harness(ports = portsWith(ProviderRepositoryImpl(fullPool)))

                assertEquals(NextStep.DONE, starved.signIn("amina", phone, proofFor = phone, email = CHANGED).next)

                assertEquals(SharedError.ServiceUnavailable, (fullPool.failure as DomainException).error, operation)
                assertEquals(STORED, storedEmail(amina), operation)
            }
            signInAgain(verified = true, email = CHANGED)
            assertEquals(CHANGED, emailOf(amina), "the next sign-in records it")
        }

    @Test
    fun `a token check that never completes changes nothing, and alerts still go to the old address`() =
        runBlocking<Unit> {
            val amina = signUp()
            val before = pg.providers.links(amina)

            val abandoned = h.signIn("amina", Phone("Stranger"), email = CHANGED)
            assertEquals(NextStep.REVERIFY_PHONE, abandoned.next)
            assertEquals(before, pg.providers.links(amina))

            // Within the same minutes the owner moves to a new phone: neither the alert nor the row takes that email.
            h.email.recipients.clear()
            val newPhone = Phone("New")
            completeOn(newPhone, h.signIn("amina", newPhone, email = STORED))

            assertEquals(listOf(STORED), h.email.recipients.toList(), "the new-phone alert")
            assertEquals(before, pg.providers.links(amina))
        }

    @Test
    fun `a wrong code, or a phone that fails attestation, leaves the stored email`() =
        runBlocking<Unit> {
            val amina = signUp()
            val stranger = Phone("Stranger")
            val onboarding = h.principalOf(h.signIn("amina", stranger, email = CHANGED).session.accessToken)
            val started = h.startPhone(StartPhoneCommand(onboarding, PhoneNumber.parse(NUMBER)!!)).data()
            val wrong = if (h.sms.lastCode() == "000000") "000001" else "000000"
            assertTrue(h.verifyCode(VerifyCodeCommand(onboarding, started.verificationId, wrong)) is Resource.Error)
            assertTrue(h.registerDevice(registration(onboarding, stranger)) is Resource.Error)
            assertEquals(STORED, emailOf(amina))

            val strict = Harness(attestation = AttestationMode.ENFORCE, attested = false, ports = pg.ports())
            val refused = strict.signIn("amina", stranger, email = CHANGED)
            val principal = strict.principalOf(refused.session.accessToken)
            strict.verifyPhone(principal)
            assertTrue(strict.registerDevice(registration(principal, stranger)) is Resource.Error)
            assertEquals(STORED, emailOf(amina))
        }

    @Test
    fun `a sign-in completed on a new phone stores the new email after alerting the old address`() =
        runBlocking<Unit> {
            val amina = signUp()
            val newPhone = Phone("New")
            h.email.recipients.clear()

            val signIn = h.signIn("amina", newPhone, email = CHANGED)
            h.verifyPhone(h.principalOf(signIn.session.accessToken))
            assertEquals(STORED, emailOf(amina), "the phone is verified, but there is no session yet")
            h.register(h.principalOf(signIn.session.accessToken), newPhone)

            assertEquals(CHANGED, emailOf(amina))
            assertEquals(listOf(STORED), h.email.recipients.toList(), "the new-phone alert")
            assertTrue(h.cache.emailChanges.isEmpty(), "kept no longer than needed")
        }

    @Test
    fun `an email that expired before the sign-in completed is not stored, and the sign-in completes`() =
        runBlocking<Unit> {
            val amina = signUp()
            val newPhone = Phone("New")
            val signIn = h.signIn("amina", newPhone, email = CHANGED)
            h.cache.emailChanges.clear()

            completeOn(newPhone, signIn)

            assertEquals(newPhone.deviceId, pg.accounts.find(amina)!!.activeDeviceId)
            assertEquals(STORED, emailOf(amina))
        }

    @Test
    fun `an unfinished sign-up stores its first email only when it completes`() =
        runBlocking<Unit> {
            h.signIn("amina", phone, email = null)
            val amina = pg.providers.ownerOf(SocialProvider.GOOGLE, "amina")!!

            val again = h.signIn("amina", phone, email = STORED)
            assertNull(storedEmail(amina))
            completeOn(phone, again)

            assertEquals(STORED, emailOf(amina))
        }

    private suspend fun storedEmail(userId: UserId): String? =
        pg.providers
            .links(userId)
            .single()
            .email

    private fun portsWith(providers: ProviderRepository): IdentityPorts =
        pg.ports().let {
            IdentityPorts(
                it.transactor,
                it.accounts,
                providers,
                it.devices,
                it.sessions,
                it.log,
                it.store,
                it.vaults,
                it.keyBackups,
            )
        }

    private suspend fun Harness.verifyPhone(onboarding: Principal) {
        val started = startPhone(StartPhoneCommand(onboarding, PhoneNumber.parse(NUMBER)!!)).data()
        verifyCode(VerifyCodeCommand(onboarding, started.verificationId, sms.lastCode())).data()
    }

    /** The phone and device steps after [signIn], through to an app session. */
    private suspend fun completeOn(phone: Phone, signIn: SignInResult) {
        val onboarding = h.principalOf(signIn.session.accessToken)
        h.verifyPhone(onboarding)
        h.registerDevice(registration(onboarding, phone)).data()
    }

    private fun registration(onboarding: Principal, phone: Phone) =
        RegisterDeviceCommand(
            onboarding,
            onboarding.deviceId,
            phone.publicKey,
            "ES256",
            null,
            "attest",
            "android",
            phone.model,
            "1.0.0",
        )

    @Test
    fun `V12 gives up instead of queueing sign-ins behind a long transaction`() {
        TestPostgres.database(identityDatabaseSpec())
        TestPostgres.superuser { db ->
            db.run("DROP SCHEMA IF EXISTS $SCRATCH CASCADE; CREATE SCHEMA $SCRATCH")
            db.run(script("V1__identity.sql"))
            db.autoCommit = false
            db.run("LOCK TABLE $SCRATCH.provider_links IN ACCESS SHARE MODE")

            val refused =
                assertFailsWith<SQLException> {
                    TestPostgres.superuser { migrator ->
                        migrator.autoCommit = false // as Flyway runs each script: in one transaction
                        migrator.run("SET statement_timeout = '20s'")
                        migrator.run(script("V12__provider_email_verified.sql"))
                    }
                }
            assertEquals("55P03", refused.sqlState, "lock_not_available")

            db.rollback()
            db.autoCommit = true
            db.run("DROP SCHEMA $SCRATCH CASCADE")
        }
    }

    @Test
    fun `V12 keeps existing rows as they are and counts them as unverified`() {
        TestPostgres.database(identityDatabaseSpec()) // the container is up; the scratch schema below is its own
        val insert = "INSERT INTO $SCRATCH.provider_links (user_id, provider, subject, email, linked_at) VALUES"
        TestPostgres.superuser { db ->
            db.run("DROP SCHEMA IF EXISTS $SCRATCH CASCADE; CREATE SCHEMA $SCRATCH")
            db.run(script("V1__identity.sql"))
            db.run("$insert ('${UUID.randomUUID()}', 'GOOGLE', 'g-1', '$STORED', now())")
            db.run("$insert ('${UUID.randomUUID()}', 'APPLE', 'a-1', NULL, now())")
            val before = db.one("SELECT string_agg(l::text, ';' ORDER BY subject) FROM $SCRATCH.provider_links l")

            db.run(script("V12__provider_email_verified.sql"))
            // A server from before the script, still running, writes without the column.
            db.run("$insert ('${UUID.randomUUID()}', 'GOOGLE', 'g-2', 'late@example.com', now())")

            val columns = "(user_id, provider, subject, email, linked_at)::text"
            val after =
                db.one(
                    "SELECT string_agg($columns, ';' ORDER BY subject) FROM $SCRATCH.provider_links " +
                        "WHERE subject <> 'g-2'",
                )
            assertEquals(before, after)
            assertEquals("3", db.one("SELECT count(*) FROM $SCRATCH.provider_links WHERE NOT email_verified"))
            db.run("DROP SCHEMA $SCRATCH CASCADE")
        }
    }

    private fun script(name: String): String =
        checkNotNull(javaClass.getResource("/db/identity/$name")) { name }.readText().replace("identity.", "$SCRATCH.")

    private fun Connection.run(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.one(sql: String): String? =
        createStatement().use { statement ->
            statement.executeQuery(sql).use { rows -> if (rows.next()) rows.getString(1) else null }
        }

    private companion object {
        const val NUMBER = "+254712345678"
        const val STORED = "amina@example.com"
        const val CHANGED = "amina.new@example.com"
        const val RELAY = "x7k2@privaterelay.appleid.com"
        const val SCRATCH = "identity_before_email_verified"
    }
}

package com.circaso.identity.data

import com.circaso.identity.Harness
import com.circaso.identity.Phone
import com.circaso.identity.api.SignInEmail
import com.circaso.identity.di.identityDatabaseSpec
import com.circaso.identity.domain.models.LinkProviderCommand
import com.circaso.identity.domain.models.NextStep
import com.circaso.identity.domain.usecases.GetSignInEmail
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.integrations.api.SocialProvider
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import kotlinx.coroutines.runBlocking
import java.sql.Connection
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `provider_links.email_verified` (V12) through the real sign-in on PostgreSQL: it always describes the email stored in
 * its row, and it never changes how a sign-in ends.
 */
class EmailVerifiedTest {
    private val pg = PostgresIdentity()
    private val h = Harness(ports = pg.ports())
    private val phone = Phone()
    private val getSignInEmail = GetSignInEmail(pg.accounts, pg.providers)

    @BeforeTest
    fun clean() = PostgresIdentity.reset()

    private suspend fun signUp(verified: Boolean = true, email: String? = STORED): UserId {
        h.social.emailVerified = verified
        h.signUp("amina", phone, "+254712345678", email)
        return pg.providers.ownerOf(SocialProvider.GOOGLE, "amina")!!
    }

    /** Signs in again on the same phone; it must end in an app session whatever the provider says of the email. */
    private suspend fun signInAgain(verified: Boolean = true, email: String? = STORED) {
        h.social.emailVerified = verified
        assertEquals(NextStep.DONE, h.signIn("amina", phone, proofFor = phone, email = email).next)
    }

    private suspend fun emailOf(userId: UserId): String? =
        (getSignInEmail(userId) as Resource.Success<SignInEmail?>).data?.value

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
    fun `a sign-in with another email, or none, says nothing about the stored one`() =
        runBlocking<Unit> {
            val amina = signUp(verified = false)
            signInAgain(verified = true, email = "other@example.com")
            signInAgain(verified = true, email = null)
            assertNull(emailOf(amina), "still unverified")

            signInAgain(verified = true)
            signInAgain(verified = false, email = "other@example.com")
            signInAgain(verified = false, email = null)
            assertEquals(STORED, emailOf(amina), "still verified")
            assertEquals(
                STORED,
                pg.providers
                    .links(amina)
                    .single()
                    .email,
                "a sign-in never changes the stored email",
            )
        }

    @Test
    fun `a login without an email is never marked verified`() =
        runBlocking<Unit> {
            val amina = signUp(verified = true, email = null)
            signInAgain(verified = true)

            assertNull(emailOf(amina))
            assertEquals(
                false,
                pg.providers
                    .links(amina)
                    .single()
                    .emailVerified,
            )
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
        }

    @Test
    fun `a sign-in succeeds even when the flag can't be written`() =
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
            } finally {
                execute("DROP FUNCTION public.refuse_flag() CASCADE")
            }

            assertNull(emailOf(amina), "not recorded")
            signInAgain(verified = true)
            assertEquals(STORED, emailOf(amina), "the next sign-in records it")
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
        const val STORED = "amina@example.com"
        const val SCRATCH = "identity_before_email_verified"
    }
}

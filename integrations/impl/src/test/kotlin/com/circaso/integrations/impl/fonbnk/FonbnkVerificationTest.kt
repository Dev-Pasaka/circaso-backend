package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerCheckLevel
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerUsdAmounts
import com.circaso.integrations.api.PartnerVerification
import com.circaso.integrations.api.PartnerVerificationAsk
import com.circaso.integrations.impl.FakeHttpClients
import com.circaso.integrations.impl.FakeHttpClients.Companion.json
import com.circaso.shared.Network
import com.circaso.shared.Resource
import kotlinx.coroutines.test.runTest
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fonbnk's own identity check, read from answers in the shape of its documentation, with made-up people. */
class FonbnkVerificationTest {
    private val samples = FonbnkSamples
    private val ask = PartnerVerificationAsk(samples.EMAIL, "KE")
    private val page = "https://pay.fonbnk.com/kyc/login?source=s&signature=made-up"

    private val rules =
        """"offrampKycRequired":false,"kycDocuments":[{"_id":"d","type":"advanced","requiredFields":[]}],""" +
            """"kycSettings":[{"operationType":"deposit","type":"basic","max":"Infinity"}]"""

    private fun reply(fields: String = "", url: String = page) =
        """{"requiredKycType":null,"reachedKycLimit":false,$rules,"kycUrls":{"basic":"b","advanced":"$url"}$fields}"""

    private suspend fun answer(body: String, status: Int = 200): Resource<PartnerVerification> =
        samples.partner { json(body, status) }.verification(Network.MAINNET, ask)

    private suspend fun read(body: String): PartnerVerification =
        assertIs<Resource.Success<PartnerVerification>>(answer(body), body).data

    private fun Resource<*>.failure(): IntegrationError {
        val error = assertIs<Resource.Error>(this)
        assertNull(error.cause, "a cause is logged")
        return assertIs<IntegrationError>(error.error)
    }

    @Test
    fun `it is asked with all four amounts or none, and the email stays whole`() =
        runTest {
            val clients = FakeHttpClients { json(reply()) }
            val partner = samples.partner(clients)
            partner.verification(Network.MAINNET, ask)
            val amounts = PartnerUsdAmounts(BigDecimal("100.0"), BigDecimal("1E+1"))
            partner.verification(Network.MAINNET, PartnerVerificationAsk(samples.EMAIL, "KE", amounts))
            val (general, exact) = clients.requests.map { it.url.parameters }
            assertEquals(setOf("userEmail", "countryIsoCode"), general.names())
            assertEquals(samples.EMAIL, general["userEmail"], "a plus must not become a space")
            val sent = listOf("depositCurrencyType", "depositAmountUsd", "payoutCurrencyType", "payoutAmountUsd")
            assertEquals(listOf("fiat", "100.0", "crypto", "10"), sent.map { exact[it] })
            assertTrue(clients.requests.all { it.url.encodedPath == "/api/v2/user/kyc" })
        }

    @Test
    fun `a link that isn't there is explained by what is missing, and only when there should be one`() {
        fun why(body: String) = FonbnkVerification.missingLink(fonbnkJson.decodeFromString(KycReply.serializer(), body))
        val unsigned = """{"requiredKycType":null,"reachedKycLimit":false,$rules,"message":"made up"}"""
        assertTrue("URL signature secret" in why(unsigned).orEmpty())
        assertNull(why(reply()))
        assertTrue("link isn't" in why(reply(url = "https://elsewhere.test/kyc")).orEmpty())
        assertNull(why(unsigned.replace("\"reachedKycLimit\":false", "\"reachedKycLimit\":true")))
        assertNull(why("""{"reachedKycLimit":false,"message":"unclear"}"""))
        assertNull(why(unsigned.replace("{\"required", "{\"passedKycType\":\"advanced\",\"required")), "they passed")
        assertTrue("URL" in why(unsigned.replace("{\"required", "{\"passedKycType\":\"basic\",\"required")).orEmpty())
    }

    @Test
    fun `a missing link is told once an hour, whoever asks`() =
        runTest {
            val unsigned = """{"requiredKycType":null,"reachedKycLimit":false,$rules,"message":"made up"}"""
            val partner = samples.partner { json(unsigned) }
            val logs = samples.logsOf { repeat(3) { partner.verification(Network.MAINNET, ask) } }
            assertEquals(1, logs.lines().count { "no usable page link" in it })
        }

    @Test
    fun `off has to be said in full, and a reply without the answer is no answer`() =
        runTest {
            val off = """{"message":"KYC is off","kycDocuments":[],"kycSettings":[],"reachedKycLimit":false}"""
            assertFalse(read(off).isOn)
            assertFalse(read(off.replace("{\"message\"", "{\"requiredKycType\":null,\"message\"")).isOn)
            val unclear =
                listOf(
                    """{"message":"Something went wrong"}""",
                    """{"message":"KYC is off","reachedKycLimit":false}""",
                    """{"message":"KYC is off","kycDocuments":[],"reachedKycLimit":false}""",
                    """{"message":"KYC is off","kycDocuments":[],"kycSettings":[]}""",
                    """{"message":"KYC is off","kycDocuments":[],"kycSettings":[],"reachedKycLimit":true}""",
                    """{"kycDocuments":[],"kycSettings":[],"reachedKycLimit":false}""",
                    """{"reachedKycLimit":false,"passedKycType":"advanced",$rules}""",
                )
            for (body in unclear) assertIs<IntegrationError.Unavailable>(answer(body).failure(), body)
            val nothingNeeded = read("""{"requiredKycType":null,"reachedKycLimit":false,$rules}""")
            assertTrue(nothingNeeded.isOn && nothingNeeded.required == null)
        }

    @Test
    fun `each level, the limit and a running check are read, and what an old record says is not relied on`() =
        runTest {
            val fresh = read(reply())
            assertTrue(fresh.isOn && !fresh.isLimitReached && !fresh.isInProgress)
            assertEquals(listOf(null, null), listOf(fresh.passed, fresh.required))
            assertEquals(page, fresh.pageUrl)

            val passed =
                read(reply(""","passedKycType":"basic","currentKycStatus":"approved-legacy"""" + ""","x":1"""))
            assertEquals(PartnerCheckLevel.BASIC, passed.passed)
            assertFalse(passed.isInProgress)
            assertTrue(read(reply(""","currentKycStatus":"initiated"""")).isInProgress)
            for (status in listOf("rejected", "invalid", "approved", "something_new")) {
                assertFalse(read(reply(""","currentKycStatus":"$status"""")).isInProgress, status)
            }
            val needed = reply().replace("\"requiredKycType\":null", "\"requiredKycType\":\"advanced\"")
            assertEquals(PartnerCheckLevel.ADVANCED, read(needed).required)
            assertTrue(read("""{"requiredKycType":"basic","reachedKycLimit":true,$rules}""").isLimitReached)
        }

    @Test
    fun `a link that could not be signed is not a check that is off`() =
        runTest {
            val empty = """"requiredKycType":null,"reachedKycLimit":false,"kycDocuments":[],"kycSettings":[]"""
            assertFalse(read("{$empty,\"message\":\"m\"}").isOn)
            val unsigned = read("""{"requiredKycType":null,"reachedKycLimit":false,$rules,"message":"no secret"}""")
            assertTrue(unsigned.isOn, "the link couldn't be signed; the check is on")
            assertNull(unsigned.pageUrl)
        }

    @Test
    fun `only Fonbnk's own page is ever handed on`() =
        runTest {
            val others =
                listOf(
                    "http://pay.fonbnk.com/kyc",
                    "https://pay.fonbnk.com.example.com/kyc",
                    "https://pay.fonbnk.com@example.com/kyc",
                    "https://example.com@pay.fonbnk.com/kyc",
                    "https://pay.fonbnk.com:8443/kyc",
                    "javascript:alert(1)",
                    "",
                    "not a link",
                )
            for (link in others) assertNull(read(reply(url = link)).pageUrl, link)
        }

    @Test
    fun `what can't be read is unavailable, and a refusal says so without the person`() =
        runTest {
            val unreadable =
                listOf(
                    "{}",
                    "[]",
                    "nonsense",
                    reply(""","passedKycType":"platinum""""),
                    reply().replace("\"requiredKycType\":null", "\"requiredKycType\":\"platinum\""),
                    """{"requiredKycType":null,$rules}""",
                )
            for (body in unreadable) assertIs<IntegrationError.Unavailable>(answer(body).failure(), body)
            val denied = answer("""{"message":"This feature is not available"}""", 403).failure()
            assertEquals(PartnerRefusal.ACCESS_DENIED, assertIs<IntegrationError.PartnerRefused>(denied).reason)
            assertIs<IntegrationError.Unavailable>(answer("{}", 500).failure())
            val testnet = samples.partner { json(reply()) }.verification(Network.TESTNET, ask)
            assertIs<IntegrationError.NotConfigured>(testnet.failure())
        }

    @Test
    fun `neither the question nor the answer prints a person or a link`() =
        runTest {
            val printed = listOf(ask, read(reply()), PartnerUsdAmounts(BigDecimal.ONE, BigDecimal.ONE)).joinToString()
            for (secret in listOf(samples.EMAIL, "signature", "pay.fonbnk.com")) assertFalse(secret in printed)
        }
}

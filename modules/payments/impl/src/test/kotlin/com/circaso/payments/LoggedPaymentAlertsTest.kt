package com.circaso.payments

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.circaso.payments.api.PaymentOrderId
import com.circaso.payments.data.support.LoggedPaymentAlerts
import com.circaso.payments.domain.models.CallKind
import com.circaso.payments.domain.models.PartnerCall
import com.circaso.payments.domain.models.PartnerCallKey
import com.circaso.shared.Network
import org.slf4j.LoggerFactory
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** The words staff read: nobody may think a request that is never sent twice will be sent again. */
class LoggedPaymentAlertsTest {
    private val logger = LoggerFactory.getLogger(LoggedPaymentAlerts::class.java) as Logger
    private val lines = ListAppender<ILoggingEvent>().also { it.start() }
    private val alerts = LoggedPaymentAlerts()
    private val key =
        PartnerCallKey(PaymentOrderId.new(), CallKind.CONFIRM_DEPOSIT, "acme", Network.TESTNET, "po-1")

    init {
        logger.addAppender(lines)
    }

    @AfterTest
    fun detach() {
        logger.detachAppender(lines)
    }

    @Test
    fun `a lost outcome says the request is never sent again, and names the order`() {
        alerts.outcomeLost(PartnerCall.claim(key, Instant.EPOCH), "IOException")
        val line = lines.list.single().formattedMessage
        assertTrue("never sent again" in line && "tried again" !in line, line)
        assertTrue("order=${key.orderId}" in line, line)
    }
}

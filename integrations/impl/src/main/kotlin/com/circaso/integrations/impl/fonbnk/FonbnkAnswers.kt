package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PartnerReply
import com.circaso.shared.Resource
import org.slf4j.LoggerFactory

/**
 * What Fonbnk's answers mean, the same for both directions. Log lines name the operation, a status and Fonbnk's error
 * code; never a URL, a body or an exception's message.
 */
internal object FonbnkAnswers {
    private val log = LoggerFactory.getLogger(FonbnkPartner::class.java)

    /** What a read comes to. [read] answers null for a body it can't make sense of. */
    fun <T> resource(
        answer: FonbnkAnswer,
        operation: String,
        read: (String) -> Resource<T>?,
    ): Resource<T> =
        when (answer) {
            is FonbnkAnswer.NotSent -> {
                unavailable(isTransient = !answer.isCircuitOpen)
            }

            FonbnkAnswer.Lost -> {
                unavailable(isTransient = true)
            }

            is FonbnkAnswer.Replied -> {
                when {
                    answer.status in SUCCESS -> read(answer.body) ?: unreadable(operation, answer.status)
                    isRefusal(answer.status) -> refused(refusal(operation, answer))
                    else -> unavailable(operation, answer)
                }
            }
        }

    /**
     * What a call that must not be repeated comes to. Only a clear no is a refusal: after a `408`, a `429`, a `5xx` or
     * an answer we can't read, Fonbnk may have done it.
     */
    fun <T> reply(
        answer: FonbnkAnswer,
        operation: String,
        read: (String) -> T?,
    ): PartnerReply<T> =
        when (answer) {
            is FonbnkAnswer.NotSent -> {
                PartnerReply.NotSent
            }

            FonbnkAnswer.Lost -> {
                PartnerReply.Unknown
            }

            is FonbnkAnswer.Replied -> {
                when {
                    answer.status in SUCCESS -> {
                        read(answer.body)?.let { PartnerReply.Accepted(it) }
                            ?: PartnerReply.Unknown.also { unreadable<T>(operation, answer.status) }
                    }

                    isRefusal(answer.status) -> {
                        PartnerReply.Refused(refusal(operation, answer))
                    }

                    else -> {
                        PartnerReply.Unknown.also { unavailable<T>(operation, answer) }
                    }
                }
            }
        }

    private fun isRefusal(status: Int): Boolean =
        status in CLIENT_ERRORS && status != REQUEST_TIMEOUT && status != TOO_MANY

    private fun refusal(operation: String, answer: FonbnkAnswer.Replied): PartnerRefusal {
        val errorCode = readOrNull(ErrorReply.serializer(), answer.body)?.errorCode
        log.warn("fonbnk refused: operation={} status={} code={}", operation, answer.status, codeWord(errorCode))
        return when (answer.status) {
            UNAUTHORIZED -> PartnerRefusal.CREDENTIALS
            FORBIDDEN -> PartnerRefusal.ACCESS_DENIED
            else -> refusalOf(errorCode)
        }
    }

    fun <T> unsupported(errorCode: String?): Resource<T> {
        log.warn("fonbnk route closed: code={}", codeWord(errorCode))
        val reason = refusalOf(errorCode)
        return refused(if (reason == PartnerRefusal.OTHER) PartnerRefusal.ROUTE_UNAVAILABLE else reason)
    }

    private fun <T> unreadable(operation: String, status: Int): Resource<T> {
        log.warn("fonbnk answer not readable: operation={} status={}", operation, status)
        return unavailable(isTransient = false)
    }

    private fun <T> unavailable(operation: String, answer: FonbnkAnswer.Replied): Resource<T> {
        log.warn("fonbnk unavailable: operation={} status={}", operation, answer.status)
        return Resource.error(
            IntegrationError.Unavailable(VENDOR, retryAfterSeconds = answer.retryAfterSeconds),
        )
    }

    private fun <T> unavailable(isTransient: Boolean): Resource<T> =
        Resource.error(IntegrationError.Unavailable(VENDOR, isTransient))

    fun <T> refused(reason: PartnerRefusal): Resource<T> = Resource.error(IntegrationError.PartnerRefused(reason))

    fun <T> notConfigured(): Resource<T> = Resource.error(IntegrationError.NotConfigured(VENDOR))

    private const val VENDOR = "Fonbnk"
    private val SUCCESS = 200..299
    private val CLIENT_ERRORS = 400..499
    private const val UNAUTHORIZED = 401
    private const val FORBIDDEN = 403
    private const val REQUEST_TIMEOUT = 408
    private const val TOO_MANY = 429
}

// Fonbnk's own words, safe to log. Each kind has the narrowest pattern that fits it, so that an address, a phone or a
// hash in its place is not repeated.

/** An error code (`ROUTE_NOT_AVAILABLE`). */
internal fun codeWord(text: String?): String = loggable(text, Regex("[A-Z_]{1,64}"))

/** A status or a transfer type (`payout_pending`). */
internal fun statusWord(text: String?): String = loggable(text, Regex("[a-z_]{1,64}"))

/** The name of a form field (`bankCode`). */
internal fun fieldWord(text: String?): String = loggable(text, Regex("[A-Za-z]{1,40}"))

/** An order's id: 24 hex digits, which neither a phone number nor an address is. */
internal fun idWord(text: String?): String = loggable(text, Regex("[0-9a-f]{24}"))

private fun loggable(text: String?, pattern: Regex): String =
    when {
        text == null -> "none"
        text.matches(pattern) -> text
        else -> "unprintable"
    }

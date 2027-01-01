package com.circaso.identity.data.logging

import com.circaso.identity.domain.ports.RefreshLog
import org.slf4j.LoggerFactory
import java.time.Duration

/** WARN for a reuse, since it signs a person out: many of them mean the rule is hitting honest phones again. */
class LoggedRefreshLog : RefreshLog {
    private val log = LoggerFactory.getLogger("com.circaso.identity.refresh")

    override fun answeredAgain(rotatedAgo: Duration) =
        log.info("lost refresh answer served again: rotatedSecondsAgo={}", rotatedAgo.seconds)

    override fun reuseEndedSession(rotatedAgo: Duration) =
        log.warn("old refresh token ended its session: rotatedSecondsAgo={}", rotatedAgo.seconds)
}

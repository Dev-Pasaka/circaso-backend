package com.circaso.identity.data.logging

import com.circaso.identity.domain.ports.ReleaseLog
import org.slf4j.LoggerFactory

/** WARN, since the person is refused for up to 7 days without a release running. */
class LoggedReleaseLog : ReleaseLog {
    private val log = LoggerFactory.getLogger("com.circaso.identity.releases")

    override fun turnKept(error: String) =
        log.warn("phone release failed and its turn wasn't given back: error={}", error)
}

package com.circaso.app

import com.circaso.infrastructure.api.HttpClients
import com.circaso.infrastructure.api.VendorHttpConfig
import com.circaso.infrastructure.impl.http.VendorHttpClients
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodedPath
import io.ktor.server.application.Application
import org.koin.dsl.module
import org.koin.ktor.plugin.KoinApplicationStarted
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Fonbnk as a server with its keys has it, with nothing of it leaving this machine: what would go to Fonbnk is written
 * down in [calls] and answered `503`. The real adapter is underneath, so a call that anything makes is seen.
 */
internal class RecordedFonbnk {
    val calls = CopyOnWriteArrayList<String>()

    /** Made-up keys; without any, Fonbnk is unavailable and would never be called. */
    val keys =
        mapOf(
            "FONBNK_CLIENT_ID" to "test-client",
            "FONBNK_API_SECRET" to Base64.getEncoder().encodeToString("test-secret".toByteArray()),
        )

    /** Before `circasoServe`: takes the vendors' place as Koin starts, before anything has asked for a client. */
    fun install(application: Application) {
        application.monitor.subscribe(KoinApplicationStarted) { started ->
            started.koin.loadModules(listOf(module { single<HttpClients> { clients } }), allowOverride = true)
        }
    }

    private val others = VendorHttpClients()
    private val fonbnk =
        VendorHttpClients(
            engine = {
                MockEngine { request ->
                    calls += "${request.method.value} ${request.url.encodedPath}"
                    respondError(HttpStatusCode.ServiceUnavailable)
                }
            },
        )
    private val clients =
        object : HttpClients {
            override fun named(name: String, configure: VendorHttpConfig.() -> Unit): HttpClient =
                (if (name.startsWith("fonbnk")) fonbnk else others).named(name, configure)
        }
}

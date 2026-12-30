package com.circaso.assistant

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.circaso.assistant.domain.models.Limits
import com.circaso.assistant.domain.models.LiveEnd
import com.circaso.assistant.domain.models.LiveEvent
import com.circaso.assistant.domain.models.LiveVoiceLine
import com.circaso.assistant.domain.models.LiveVoiceStart
import com.circaso.assistant.domain.models.Role
import com.circaso.assistant.domain.support.AssistantConfig
import com.circaso.assistant.domain.support.LiveConversation
import com.circaso.assistant.domain.support.today
import com.circaso.integrations.api.AudioSpan
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.ModelPurpose
import com.circaso.integrations.api.ModelResponse
import com.circaso.integrations.api.ModelStreamEvent
import com.circaso.integrations.api.ModelUsage
import com.circaso.integrations.api.ToolCall
import com.circaso.integrations.api.TranscriptionEvent
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun JsonObject.type() = this["type"]?.jsonPrimitive?.content

/** A11, the live voice socket, end to end on Ktor's test host with a scripted transcription, voice and model. */
class LiveVoiceTest {
    private val logs = ListAppender<ILoggingEvent>()

    /**
     * A copy of the captured log lines. The server logs on its own threads while a test reads, and ListAppender's list
     * is a plain ArrayList: appends hold the appender's lock (AppenderBase.doAppend), so copying under it never meets a
     * write half-way (a ConcurrentModificationException, now and then, before this).
     */
    private fun logLines(): List<ILoggingEvent> = synchronized(logs) { logs.list.toList() }

    private val assistantLog = LoggerFactory.getLogger("com.circaso.assistant") as Logger

    @BeforeTest
    fun listen() {
        logs.start()
        assistantLog.addAppender(logs)
        assistantLog.level = Level.DEBUG
    }

    @AfterTest
    fun stop() {
        assistantLog.detachAppender(logs)
    }

    /** What the phone received: JSON text frames and audio, in order. */
    private class Received {
        val frames = mutableListOf<Any>()

        val json: List<JsonObject> get() = frames.filterIsInstance<JsonObject>()

        fun ofType(type: String) = json.filter { it.type() == type }
    }

    private fun JsonObject.text(field: String) = this[field]!!.jsonPrimitive.content

    private suspend fun DefaultClientWebSocketSession.auth(
        token: String = "user-token",
        language: String? = "en",
        agentToken: String = "agent-tok",
    ) = send(
        Frame.Text(
            """{"type":"auth","accessToken":"$token","agentToken":"$agentToken"""" +
                (language?.let { ""","language":"$it"""" } ?: "") + "}",
        ),
    )

    /** Reads frames into [into] until [done] holds, failing after a few seconds. */
    private suspend fun DefaultClientWebSocketSession.readUntil(into: Received, done: (Received) -> Boolean) =
        withTimeout(5_000) {
            while (!done(into)) {
                when (val frame = incoming.receive()) {
                    is Frame.Text -> into.frames += Json.parseToJsonElement(frame.readText()).jsonObject
                    is Frame.Binary -> into.frames += frame.readBytes()
                    else -> Unit
                }
            }
        }

    /** Reads to the end of the socket; the close reason, or null if it closed without one. */
    private suspend fun DefaultClientWebSocketSession.readToClose(into: Received): CloseReason? {
        withTimeout(5_000) {
            for (frame in incoming) {
                when (frame) {
                    is Frame.Text -> into.frames += Json.parseToJsonElement(frame.readText()).jsonObject
                    is Frame.Binary -> into.frames += frame.readBytes()
                    else -> Unit
                }
            }
        }
        return closeReason.await()
    }

    private fun ApplicationTestBuilder.phone() = createClient { install(WebSockets) }

    private suspend fun ScriptedEars.session() = withTimeout(3_000) { opened.receive() }

    private suspend fun awaitLatch(latch: CountDownLatch) =
        withContext(Dispatchers.IO) { assertTrue(latch.await(5, TimeUnit.SECONDS)) }

    private suspend fun eventually(check: suspend () -> Boolean) =
        withTimeout(5_000) {
            while (!check()) delay(20)
        }

    private suspend fun DefaultClientWebSocketSession.hangUp(into: Received): CloseReason? {
        send(Frame.Text("""{"type":"end"}"""))
        return readToClose(into)
    }

    private fun voiceSeconds(live: LiveHarness) =
        runBlocking {
            live.h.quota.voiceSeconds(live.userId, Clock.systemUTC().today())
        }

    @Test
    fun `a spoken turn is an A2 turn, and the reply comes back as text and audio, sentence by sentence`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model
                .call("searchContacts", """{"query":"Mum"}""")
                .say("You sent Mum 2,000 shillings yesterday. Anything else?")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ready = got.ofType("ready").single()
                assertEquals(120, ready["voiceSecondsLeft"]!!.jsonPrimitive.long)
                assertEquals("mulaw", ready["audio"]!!.jsonObject.text("encoding"))
                assertEquals("8000", ready["audio"]!!.jsonObject.text("sampleRate"))

                val ears = live.ears.session()
                send(Frame.Binary(true, byteArrayOf(1, 2, 3)))
                ears.push(
                    TranscriptionEvent.SpeechStarted,
                    TranscriptionEvent.Interim("how much did"),
                    TranscriptionEvent.Final("how much did I send Mum", endOfTurn = true),
                )
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                send(Frame.Text("""{"type":"end"}"""))
                val closed = readToClose(got)

                assertContentEquals(byteArrayOf(1, 2, 3), ears.frames.single(), "the phone's Opus reaches Nova-3")
                assertEquals(CloseReason.Codes.NORMAL.code, closed?.code)
                assertEquals("ended", got.ofType("closing").single().text("reason"))
            }

            val transcripts = got.ofType("transcript")
            assertEquals("how much did", transcripts.first().text("text"))
            assertEquals(false, transcripts.first()["final"]!!.jsonPrimitive.boolean)
            assertEquals("how much did I send Mum", transcripts.last().text("text"))
            assertEquals("how much did I send Mum", got.ofType("turn").single().text("text"))

            // The first sentence's text comes as its audio starts; the second when the audio reaches it (here, the end of
            // a reply far shorter than it reads), all before reply_done. One Flush for the whole reply.
            // (The turn's `timing` frame goes out among them, once its first audio has.)
            val afterTurn = got.frames.dropWhile { !(it is JsonObject && it.type() == "turn") }.drop(1)
            val untilDone =
                afterTurn
                    .takeWhile { !(it is JsonObject && it.type() == "reply_done") }
                    .filterNot { it is JsonObject && it.type() == "mascot" }
            // Asha says what she is doing while the tool runs (decision 2026-10-31), before any of the reply.
            val status = (untilDone.first() as JsonObject)
            assertEquals("tool_status", status.type())
            assertEquals("searchContacts", status.text("tool"))
            assertEquals("Looking at your contacts…", status.text("label"))
            assertEquals("tool_done", (untilDone[1] as JsonObject).type())
            assertEquals(true, (untilDone[1] as JsonObject)["ok"]!!.jsonPrimitive.boolean)
            val replies = untilDone.drop(2)
            assertEquals("You sent Mum 2,000 shillings yesterday.", (replies.first() as JsonObject).text("text"))
            assertEquals(
                listOf("You sent Mum 2,000 shillings yesterday.", "Anything else?"),
                replies.filterIsInstance<JsonObject>().filter { it.type() == "reply" }.map { it.text("text") },
            )
            assertEquals(
                listOf("You sent Mum 2,000 shillings yesterday.", "Anything else?"),
                replies.filterIsInstance<ByteArray>().map { String(it) },
            )
            assertEquals(
                1,
                live.voice.sessions
                    .single()
                    .flushes
                    .get(),
                "one Flush per reply",
            )
            val done = got.ofType("reply_done").single()
            assertEquals(true, done["spoken"]!!.jsonPrimitive.boolean)
            assertEquals(
                "You sent Mum 2,000 shillings yesterday. Anything else?",
                done["message"]!!.jsonObject.text("text"),
            )

            // The mascot (decision 2026-11-04): the tool frames carry her activity, a `mascot` frame comes before the
            // first sentence, and the last, `done`, right after `reply_done`, once her voice has finished.
            assertEquals("thinking", status.text("activity"))
            assertEquals("office", status.text("scene"))
            val json = got.json
            val firstReply = json.indexOfFirst { it.type() == "reply" }
            val speaking = json.indexOfFirst { it.type() == "mascot" }
            assertTrue(speaking in 0 until firstReply, "a mascot frame before the first sentence")
            assertEquals("speaking", json[speaking].text("activity"))
            val after = json[json.indexOfFirst { it.type() == "reply_done" } + 1]
            assertEquals("mascot", after.type())
            assertEquals("done", after.text("activity"))

            assertEquals(
                listOf(ModelPurpose.VOICE, ModelPurpose.VOICE),
                live.h.model.requests
                    .map { it.purpose },
                "every step of a spoken turn runs on the voice model",
            )
            // Exactly A2: the agent token reached the tools, the turn counted, the exchange and its audit were saved.
            assertEquals(
                "agent-tok",
                live.h.tools.calls
                    .single()
                    .token,
            )
            val me = live.userId
            val day = Clock.systemUTC().today()
            assertEquals(1, live.h.quota.textTurns(me, day))
            assertEquals(
                listOf(Role.USER to "how much did I send Mum", Role.ASHA to done["message"]!!.jsonObject.text("text")),
                live.h.memory.messages
                    .sortedBy { it.messageId }
                    .map { it.role to it.text },
            )
            assertEquals(
                "TURN",
                live.h.memory.audit
                    .single()
                    .kind,
            )
            assertTrue(
                live.ears.sessions
                    .single()
                    .isClosed &&
                    live.voice.sessions
                        .single()
                        .isClosed,
            )
        }

    @Test
    fun `the voice chosen on the auth frame speaks the whole conversation, and the ready frame names it`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.say("You sent Mum 2,000 shillings.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                send(
                    Frame.Text(
                        """{"type":"auth","accessToken":"user-token","agentToken":"agent-tok","voice":"orion"}""",
                    ),
                )
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                assertEquals("orion", got.ofType("ready").single().text("voice"))

                // a later auth frame refreshes tokens only: the conversation keeps its voice
                send(
                    Frame.Text(
                        """{"type":"auth","accessToken":"fresh-token","agentToken":"agent-tok","voice":"zeus"}""",
                    ),
                )
                live.ears.session().push(TranscriptionEvent.Final("how much did I send Mum", endOfTurn = true))
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }

            assertEquals(listOf<String?>("orion"), live.voice.voices, "one voice session, opened in Orion")
            assertEquals(
                listOf("You sent Mum 2,000 shillings."),
                live.voice.sessions
                    .single()
                    .spoken,
            )
            assertTrue(
                live.h.fallbacks.seen
                    .isEmpty(),
            )
        }

    @Test
    fun `an unknown or missing voice on the auth frame is the default, with no error`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)

            for (frame in listOf(
                """{"type":"auth","accessToken":"user-token","agentToken":"agent-tok","voice":"robot"}""",
                """{"type":"auth","accessToken":"user-token","agentToken":"agent-tok"}""",
            )) {
                val got = Received()
                phone().webSocket("/v1/assistant/voice/live") {
                    send(Frame.Text(frame))
                    readUntil(got) { it.ofType("ready").isNotEmpty() }
                    assertEquals("luna", got.ofType("ready").single().text("voice"))
                    hangUp(got)
                }
                assertTrue(got.ofType("error").isEmpty())
            }

            assertEquals(listOf<String?>("luna", "luna"), live.voice.voices)
            assertEquals(listOf<Pair<String?, String>>("robot" to "luna", null to "luna"), live.h.fallbacks.seen)
        }

    @Test
    fun `each sentence goes to the voice as soon as the model has written it, with one Flush at the end`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val gate = CompletableDeferred<Unit>()
            live.h.model.streamed("You sent Mum 2,000 shillings. Any", "thing else?", gate = gate)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("how much did I send Mum", endOfTurn = true))

                eventually {
                    live.voice.sessions
                        .singleOrNull()
                        ?.spoken
                        ?.isNotEmpty() == true
                }
                val voice = live.voice.sessions.single()
                assertEquals(listOf("You sent Mum 2,000 shillings."), voice.spoken, "spoken while the model writes")
                assertEquals(0, voice.flushes.get())

                gate.complete(Unit)
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                assertEquals(listOf("You sent Mum 2,000 shillings.", "Anything else?"), voice.spoken)
                assertEquals(1, voice.flushes.get(), "one Flush per reply")
                hangUp(got)
            }

            assertEquals(
                listOf("You sent Mum 2,000 shillings.", "Anything else?"),
                got.ofType("reply").map { it.text("text") },
            )
            assertEquals(
                "You sent Mum 2,000 shillings. Anything else?",
                got
                    .ofType("reply_done")
                    .single()["message"]!!
                    .jsonObject
                    .text("text"),
            )
        }

    @Test
    fun `a model that fails after some text lets out the sentences queued, then an error, and saves nothing`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.streamed(
                "You sent Mum 2,000 shillings. Any",
                "thing",
                end = ModelStreamEvent.Failed(IntegrationError.Unavailable("model")),
            )
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("how much did I send Mum", endOfTurn = true))
                readUntil(got) { it.ofType("error").isNotEmpty() && it.ofType("reply").isNotEmpty() }
                hangUp(got)
            }

            val voice = live.voice.sessions.single()
            assertEquals(listOf("You sent Mum 2,000 shillings."), voice.spoken, "the half sentence is never spoken")
            assertEquals(1, voice.flushes.get(), "what was queued is let out")
            assertEquals("assistant.model_unavailable", got.ofType("error").single().text("code"))
            assertTrue(got.ofType("reply_done").isEmpty())
            assertTrue(
                live.h.memory.messages
                    .isEmpty(),
                "a failed turn saves nothing",
            )
        }

    @Test
    fun `text before a device tool is flushed on its own, a stale Flushed is ignored, and the reply holds both`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model
                .streamed("Let me look in your chats. ", toolCalls = listOf(ToolCall("c9", "searchChats", "{}")))
                .streamed("You agreed KES 2,000.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val voice = live.voice.sessions.single()
                voice.holdsFlushed = true
                live.ears.session().push(TranscriptionEvent.Final("what did the chama agree", endOfTurn = true))
                readUntil(got) { it.ofType("tool_request").isNotEmpty() }
                val request = got.ofType("tool_request").single()
                send(
                    Frame.Text(
                        """{"type":"tool_results","turnId":"${request.text("turnId")}","callId":"c9",""" +
                            """"snippets":[{"chatId":"family","chatName":"Family","sender":"Amina",""" +
                            """"at":"2026-10-20T10:00:00Z","text":"2,000 each"}]}""",
                    ),
                )
                eventually { voice.flushes.get() == 2 }

                // the first reply's Flushed comes late: it must not end the second reply
                voice.releaseFlushed()
                withContext(Dispatchers.Default) {
                    withTimeoutOrNull(1_000) { readUntil(got) { it.ofType("reply_done").isNotEmpty() } }
                }
                assertTrue(got.ofType("reply_done").isEmpty(), "the second reply waits for its own Flushed")

                voice.releaseFlushed()
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }

            assertEquals(
                listOf("Let me look in your chats.", "You agreed KES 2,000."),
                live.voice.sessions
                    .single()
                    .spoken,
            )
            assertEquals(
                "Let me look in your chats.\n\nYou agreed KES 2,000.",
                got
                    .ofType("reply_done")
                    .single()["message"]!!
                    .jsonObject
                    .text("text"),
            )
        }

    @Test
    fun `nothing said is stored beyond the turn's text, and no log line carries audio or words`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.say("Your secret balance is 4,200 shillings.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("what is my hidden balance", endOfTurn = true))
                send(Frame.Binary(true, "opus-bytes-xyz".toByteArray()))
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                send(Frame.Text("""{"type":"end"}"""))
                readToClose(got)
            }

            assertEquals(2, live.h.memory.messages.size, "the question and the answer as text, nothing else")
            assertTrue(
                live.h.memory.audit
                    .none { "hidden balance" in it.detail || "secret balance" in it.detail },
            )
            // The phone sees the close before the server writes its closing line, so wait for it.
            withTimeoutOrNull(5_000) {
                while (logLines().none { "live voice closed" in it.formattedMessage }) delay(20)
            }
            val lines = logLines().map { it.formattedMessage + " " + it.argumentArray.orEmpty().joinToString() }
            assertTrue(lines.any { "live voice closed" in it }, "the socket's life is logged")
            assertTrue(
                lines.none { "hidden balance" in it || "secret balance" in it || "opus-bytes" in it },
                "no log line carries what was said or heard",
            )
        }

    @Test
    fun `talking over Asha clears her speech and the new words become the next turn`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val asked = CountDownLatch(1)
            val thinking = CountDownLatch(1)
            live.h.model
                .then {
                    asked.countDown()
                    thinking.await(5, TimeUnit.SECONDS)
                    Resource.success(ModelResponse("Your balance is 4,200 shillings.", emptyList(), ModelUsage(10, 5)))
                }.say("I'm well, thank you.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("what is my balance", endOfTurn = true))
                readUntil(got) { it.ofType("turn").isNotEmpty() }
                awaitLatch(asked) // the model has the first question: Asha is thinking

                // voice activity alone never stops her (noise trips it too); the person's words do
                ears.push(TranscriptionEvent.SpeechStarted)
                ears.push(TranscriptionEvent.Final("never mind, how are you", endOfTurn = true))
                readUntil(got) { it.ofType("interrupted").isNotEmpty() && it.ofType("reply_done").isNotEmpty() }

                thinking.countDown()
                readUntil(got) { it.ofType("reply_done").size == 2 }
                send(Frame.Text("""{"type":"end"}"""))
                readToClose(got)
            }

            assertEquals(
                1,
                live.voice.sessions
                    .single()
                    .clears
                    .get(),
                "the speech provider's queue was cleared",
            )
            assertEquals(
                listOf("what is my balance", "never mind, how are you"),
                got.ofType("turn").map { it.text("text") },
            )
            assertEquals(listOf("I'm well, thank you."), got.ofType("reply").map { it.text("text") })
            assertEquals(listOf("I'm well, thank you."), got.frames.filterIsInstance<ByteArray>().map { String(it) })
            val (heard, stale) = got.ofType("reply_done")
            assertEquals(true, heard["spoken"]!!.jsonPrimitive.boolean)
            assertEquals(false, stale["spoken"]!!.jsonPrimitive.boolean, "the reply talked over is not spoken")
            assertEquals(4, live.h.memory.messages.size, "both turns are still in the Asha chat")

            // Each turn is timed once. The one talked over while Asha was thinking reached none of its stamps.
            val (cut, answered) = got.ofType("timing")
            assertEquals(1, cut["turn"]!!.jsonPrimitive.int)
            assertEquals(JsonNull, cut["modelFirstTextMs"])
            assertEquals(JsonNull, cut["firstSentenceMs"])
            assertEquals(JsonNull, cut["firstAudioMs"])
            assertTrue(
                got.json.indexOf(cut) > got.json.indexOfFirst { it.type() == "interrupted" },
                "timed as it is cut off",
            )
            assertEquals(3, answered["turn"]!!.jsonPrimitive.int, "the barge-in took a generation")
            assertTrue(answered["firstAudioMs"] !is JsonNull)
            assertEquals(LiveEvent.Timing(1, null, null, null), live.timings.first())
            assertEquals(2, live.timings.size)
        }

    @Test
    fun `each turn is timed once, from the end of speech to the model's first words, sentence and audio`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val gate = CompletableDeferred<Unit>()
            live.h.model.streamed("Your balance is 4,200 shillings. Any", "thing else?", gate = gate)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("what is my balance", endOfTurn = true))
                // the first sentence is queued while the model still writes; its audio comes with the one Flush
                eventually {
                    live.voice.sessions
                        .singleOrNull()
                        ?.spoken
                        ?.isNotEmpty() == true
                }
                delay(30)
                gate.complete(Unit)
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }

            val timing = got.ofType("timing").single()
            assertEquals(1, timing["turn"]!!.jsonPrimitive.int)
            val firstText = timing["modelFirstTextMs"]!!.jsonPrimitive.long
            val firstSentence = timing["firstSentenceMs"]!!.jsonPrimitive.long
            val firstAudio = timing["firstAudioMs"]!!.jsonPrimitive.long
            assertTrue(firstText in 0..firstSentence, "the model writes before a sentence is whole")
            assertTrue(firstAudio >= firstSentence + 30, "the audio came only after the rest was written")
            assertTrue(
                got.frames.indexOf(timing) > got.frames.indexOfFirst { it is ByteArray },
                "timed once the first audio has gone to the phone",
            )
            assertEquals(listOf(LiveEvent.Timing(1, firstText, firstSentence, firstAudio)), live.timings)
        }

    @Test
    fun `her own words heard back from the loudspeaker do not stop her, charge, or become a question`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model
                .say("Your balance is four thousand two hundred shillings. Anything else?")
                .say("Ok.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("what is my balance", endOfTurn = true))
                readUntil(got) { it.ofType("reply").size == 2 }
                // the phone's loudspeaker reaches its microphone: the transcriber hears her, a little garbled
                ears.push(
                    TranscriptionEvent.SpeechStarted,
                    TranscriptionEvent.Interim("your balance is", AudioSpan(2.0, 3.0)),
                    TranscriptionEvent.Interim("your balance is four thousand two hundred", AudioSpan(2.0, 4.0)),
                    TranscriptionEvent.Final(
                        "your balance is four thousand two hundred shillings",
                        endOfTurn = true,
                        audio = AudioSpan(2.0, 5.0),
                    ),
                )
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                delay(300)
                assertTrue(got.ofType("interrupted").isEmpty(), "her echo is not a barge-in")
                assertEquals(
                    listOf("what is my balance"),
                    got.ofType("turn").map { it.text("text") },
                    "her echo is not a question",
                )
                assertTrue(
                    got.ofType("transcript").none { it.text("text").startsWith("your balance") },
                    "her echo is not shown",
                )
                // the person really talking over her is heard as before
                ears.push(TranscriptionEvent.Final("and is that all", endOfTurn = true, audio = AudioSpan(6.0, 7.0)))
                readUntil(got) { it.ofType("reply_done").size == 2 }
                hangUp(got)
            }
            assertEquals(
                true,
                got
                    .ofType("reply_done")
                    .first()["spoken"]!!
                    .jsonPrimitive.boolean,
            )
            assertEquals(listOf("what is my balance", "and is that all"), got.ofType("turn").map { it.text("text") })
            assertEquals(
                1,
                voiceSeconds(live),
                "only the person's own second is charged, not her echo (was ${voiceSeconds(live)})",
            )
        }

    // ---- barge-in needs evidence of the person (2026-11-07) ----------------------------------------------------

    @Test
    fun `a filler or a lone guess while Asha is thinking does not cut off her answer`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val asked = CountDownLatch(1)
            val thinking = CountDownLatch(1)
            live.h.model.then {
                asked.countDown()
                thinking.await(5, TimeUnit.SECONDS)
                Resource.success(ModelResponse("Your balance is 4,200 shillings.", emptyList(), ModelUsage(10, 5)))
            }
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("what is my balance", endOfTurn = true))
                readUntil(got) { it.ofType("turn").isNotEmpty() }
                awaitLatch(asked) // Asha is thinking

                // a cough, then the transcriber guessing on noise: voice activity, one word, fillers
                ears.push(
                    TranscriptionEvent.SpeechStarted,
                    TranscriptionEvent.Interim("you", AudioSpan(3.0, 3.6)),
                    TranscriptionEvent.Final("you", endOfTurn = false, audio = AudioSpan(3.0, 3.6)),
                    TranscriptionEvent.Interim("uh um", AudioSpan(3.7, 4.4)),
                    TranscriptionEvent.Final("uh um the", endOfTurn = true, audio = AudioSpan(3.7, 4.5)),
                )
                // a backchannel, settled and repeated, is listening, not interrupting
                ears.push(
                    TranscriptionEvent.Interim("okay", AudioSpan(8.0, 8.6)),
                    TranscriptionEvent.Interim("okay", AudioSpan(8.0, 8.7)),
                    TranscriptionEvent.Final("okay", endOfTurn = false, audio = AudioSpan(8.0, 8.7)),
                    TranscriptionEvent.TurnEnded,
                )
                // a lone first guess at a word the transcriber then drops is noise
                ears.push(
                    TranscriptionEvent.Interim("hey", AudioSpan(10.0, 10.2)),
                    TranscriptionEvent.Final("", endOfTurn = true, audio = AudioSpan(10.0, 10.2)),
                )
                delay(300)
                assertTrue(got.ofType("interrupted").isEmpty(), "noise is not a barge-in")

                thinking.countDown()
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }

            assertTrue(got.ofType("interrupted").isEmpty())
            assertEquals(
                listOf("what is my balance"),
                got.ofType("turn").map { it.text("text") },
                "noise is no question",
            )
            assertTrue(
                got.ofType("transcript").none { it.text("text") in setOf("you", "uh um", "uh um the", "okay", "hey") },
                "noise is not shown",
            )
            assertEquals(
                true,
                got
                    .ofType("reply_done")
                    .single()["spoken"]!!
                    .jsonPrimitive.boolean,
                "her answer is heard",
            )
            assertEquals(
                listOf("Your balance is 4,200 shillings."),
                got.frames.filterIsInstance<ByteArray>().map { String(it) },
                "her answer is spoken",
            )
            assertEquals(
                0,
                live.voice.sessions
                    .single()
                    .clears
                    .get(),
                "her voice is never cleared",
            )
            assertEquals(0, voiceSeconds(live), "the noise is not charged (was ${voiceSeconds(live)})")
        }

    @Test
    fun `a filler, a backchannel or a short burst while Asha speaks does not stop her`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.say("a".repeat(11_999) + ".") // 1.5 s of 8 kHz mulaw
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("tell me a story", endOfTurn = true))
                readUntil(got) { it.frames.filterIsInstance<ByteArray>().sumOf { a -> a.size } == 12_000 }
                // her audio is playing on the phone
                ears.push(
                    TranscriptionEvent.SpeechStarted,
                    TranscriptionEvent.Interim("mm", AudioSpan(2.0, 2.5)),
                    TranscriptionEvent.Interim("mm hmm", AudioSpan(2.0, 2.9)),
                    TranscriptionEvent.Final("mm hmm", endOfTurn = false, audio = AudioSpan(2.0, 2.9)),
                    TranscriptionEvent.Interim("right", AudioSpan(4.5, 5.0)),
                    TranscriptionEvent.Interim("right", AudioSpan(4.5, 5.1)),
                    TranscriptionEvent.Final("right", endOfTurn = false, audio = AudioSpan(4.5, 5.1)),
                    // a click transcribed as a real word, settled, but 150 ms long: too short while she plays
                    TranscriptionEvent.Interim("hey", AudioSpan(7.0, 7.1)),
                    TranscriptionEvent.Interim("hey", AudioSpan(7.0, 7.15)),
                    TranscriptionEvent.Final("hey", endOfTurn = true, audio = AudioSpan(7.0, 7.15)),
                )
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }

            assertTrue(got.ofType("interrupted").isEmpty(), "noise is not a barge-in")
            assertEquals(listOf("tell me a story"), got.ofType("turn").map { it.text("text") }, "noise is no question")
            assertTrue(got.ofType("transcript").none { it.text("text") == "hey" }, "noise is not shown")
            assertEquals(
                true,
                got
                    .ofType("reply_done")
                    .single()["spoken"]!!
                    .jsonPrimitive.boolean,
                "played to the end",
            )
            assertEquals(
                0,
                live.voice.sessions
                    .single()
                    .clears
                    .get(),
                "her voice is never cleared",
            )
            val charged = voiceSeconds(live)
            assertTrue(charged in 1..2, "only her 1.5 s of playback is charged, not the 2 s of noise (was $charged)")
        }

    @Test
    fun `one real word for 300 ms stops her, and the words held before lead the next turn`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model
                .say("a".repeat(79_999) + ".") // 10 s of 8 kHz mulaw
                .say("Ok.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("tell me a story", endOfTurn = true))
                readUntil(got) { it.frames.filterIsInstance<ByteArray>().sumOf { a -> a.size } == 80_000 }
                // a word in 200 ms while her voice plays: as short as a click or a burst of noise, held
                ears.push(TranscriptionEvent.Final("stop", endOfTurn = false, audio = AudioSpan(1.0, 1.2)))
                delay(300)
                assertTrue(got.ofType("interrupted").isEmpty(), "a word in 200 ms is not enough while she plays")
                // the stretch goes on: 600 ms of the person's speech, the held word now settled and long enough
                ears.push(TranscriptionEvent.Interim("please", AudioSpan(1.3, 1.6)))
                readUntil(got) { it.ofType("interrupted").isNotEmpty() && it.ofType("reply_done").isNotEmpty() }
                ears.push(TranscriptionEvent.Final("please", endOfTurn = true, audio = AudioSpan(1.3, 1.6)))
                readUntil(got) { it.ofType("reply_done").size == 2 }
                hangUp(got)
            }

            assertEquals(
                1,
                live.voice.sessions
                    .single()
                    .clears
                    .get(),
                "her voice was cleared",
            )
            assertEquals(
                false,
                got
                    .ofType("reply_done")
                    .first()["spoken"]!!
                    .jsonPrimitive.boolean,
                "talked over",
            )
            assertEquals(
                listOf("tell me a story", "stop please"),
                got.ofType("turn").map { it.text("text") },
                "the held words are the person's once the stretch shows it",
            )
        }

    @Test
    fun `a single real word interrupts as soon as an interim keeps it for one update and it has lasted 300 ms`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model
                .say("a".repeat(79_999) + ".") // 10 s of 8 kHz mulaw
                .say("Ok.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("tell me a story", endOfTurn = true))
                readUntil(got) { it.frames.filterIsInstance<ByteArray>().sumOf { a -> a.size } == 80_000 }
                // the transcriber's first guess, still being made up: not yet
                ears.push(TranscriptionEvent.SpeechStarted, TranscriptionEvent.Interim("wait", AudioSpan(1.0, 1.2)))
                delay(300)
                assertTrue(got.ofType("interrupted").isEmpty(), "a first guess at a word is not settled")
                // the next interim keeps it, and the word has lasted 350 ms: the person, no final needed
                ears.push(TranscriptionEvent.Interim("wait", AudioSpan(1.0, 1.35)))
                readUntil(got) {
                    it.ofType("interrupted").isNotEmpty() &&
                        it.ofType("reply_done").isNotEmpty() &&
                        it.ofType("transcript").any { t -> t.text("text") == "wait" }
                }
                ears.push(TranscriptionEvent.Final("wait", endOfTurn = true, audio = AudioSpan(1.0, 1.4)))
                readUntil(got) { it.ofType("reply_done").size == 2 }
                hangUp(got)
            }

            assertEquals(
                1,
                live.voice.sessions
                    .single()
                    .clears
                    .get(),
                "her voice was cleared",
            )
            assertEquals(
                false,
                got
                    .ofType("reply_done")
                    .first()["spoken"]!!
                    .jsonPrimitive.boolean,
                "talked over: kept as text, unspoken",
            )
            assertEquals(listOf("tell me a story", "wait"), got.ofType("turn").map { it.text("text") })
        }

    @Test
    fun `while Asha is only thinking one settled real word stops her, however short`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val asked = CountDownLatch(1)
            val thinking = CountDownLatch(1)
            live.h.model
                .then {
                    asked.countDown()
                    thinking.await(5, TimeUnit.SECONDS)
                    Resource.success(ModelResponse("Your balance is 4,200 shillings.", emptyList(), ModelUsage(10, 5)))
                }.say("Sure.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("what is my balance", endOfTurn = true))
                readUntil(got) { it.ofType("turn").isNotEmpty() }
                awaitLatch(asked) // Asha is thinking: nothing of hers is playing, so there is no echo to wait out
                // "hold" is written past in this first interim, and 150 ms is fine with no voice of hers to hear back
                ears.push(TranscriptionEvent.Interim("hold on", AudioSpan(3.0, 3.15)))
                readUntil(got) { it.ofType("interrupted").isNotEmpty() }
                ears.push(TranscriptionEvent.Final("hold on", endOfTurn = true, audio = AudioSpan(3.0, 3.3)))
                thinking.countDown()
                readUntil(got) { it.ofType("reply_done").size == 2 }
                hangUp(got)
            }

            assertEquals(listOf("what is my balance", "hold on"), got.ofType("turn").map { it.text("text") })
            assertEquals(
                listOf(false, true),
                got.ofType("reply_done").map { it["spoken"]!!.jsonPrimitive.boolean }.sorted(),
                "the answer she was thinking of is kept, unspoken; the next one is heard",
            )
            assertEquals(4, live.h.memory.messages.size, "both turns are in the Asha chat")
        }

    @Test
    fun `the phone's interrupt stops her at once, unspoken, and the person's next words are the next turn`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model
                .say("a".repeat(79_999) + ".") // 10 s of 8 kHz mulaw
                .say("Sure, yesterday was quiet.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("tell me a story", endOfTurn = true))
                readUntil(got) { it.frames.filterIsInstance<ByteArray>().sumOf { a -> a.size } == 80_000 }
                // the transcriber's first guess, far below the word rule's bar: alone it would never stop her
                ears.push(TranscriptionEvent.SpeechStarted, TranscriptionEvent.Interim("what", AudioSpan(1.0, 1.1)))
                delay(200)
                assertTrue(got.ofType("interrupted").isEmpty(), "the word rule alone has not stopped her")
                // the phone's voice activity detector has: it stopped her audio and says so
                send(Frame.Text("""{"type":"interrupt","at":"2026-11-07T10:00:00.000Z"}"""))
                readUntil(got) { it.ofType("interrupted").isNotEmpty() && it.ofType("reply_done").isNotEmpty() }
                ears.push(
                    TranscriptionEvent.Final("what about yesterday", endOfTurn = true, audio = AudioSpan(1.0, 1.9)),
                )
                readUntil(got) { it.ofType("reply_done").size == 2 }
                hangUp(got)
            }

            assertEquals(
                1,
                live.voice.sessions
                    .single()
                    .clears
                    .get(),
                "her voice was cleared",
            )
            assertEquals(1, got.ofType("interrupted").size)
            assertEquals(
                listOf(false, true),
                got.ofType("reply_done").map { it["spoken"]!!.jsonPrimitive.boolean },
                "the story is kept unspoken; the next answer is heard",
            )
            assertEquals(
                listOf("tell me a story", "what about yesterday"),
                got.ofType("turn").map { it.text("text") },
            )
            assertTrue(
                logLines().any {
                    it.formattedMessage.startsWith("live voice interrupt:") &&
                        "outcome=barged_in" in it.formattedMessage
                },
            )
            assertTrue(logLines().none { "what about" in it.formattedMessage }, "no words in the logs")
        }

    @Test
    fun `the phone's interrupt while Asha is thinking cancels her answer before a word of it is spoken`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val asked = CountDownLatch(1)
            val thinking = CountDownLatch(1)
            live.h.model
                .then {
                    asked.countDown()
                    thinking.await(5, TimeUnit.SECONDS)
                    Resource.success(ModelResponse("Your balance is 4,200 shillings.", emptyList(), ModelUsage(10, 5)))
                }.say("Ok.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("what is my balance", endOfTurn = true))
                readUntil(got) { it.ofType("turn").isNotEmpty() }
                awaitLatch(asked)
                send(Frame.Text("""{"type":"interrupt"}"""))
                readUntil(got) { it.ofType("interrupted").isNotEmpty() }
                thinking.countDown()
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                ears.push(TranscriptionEvent.Final("actually never mind", endOfTurn = true))
                readUntil(got) { it.ofType("reply_done").size == 2 }
                hangUp(got)
            }

            assertEquals(
                false,
                got
                    .ofType("reply_done")
                    .first()["spoken"]!!
                    .jsonPrimitive.boolean,
            )
            assertEquals(listOf("Ok."), got.ofType("reply").map { it.text("text") }, "nothing of the first answer")
            assertEquals(listOf("Ok."), got.frames.filterIsInstance<ByteArray>().map { String(it) })
            assertEquals(
                listOf("what is my balance", "actually never mind"),
                got.ofType("turn").map { it.text("text") },
            )
            assertEquals(4, live.h.memory.messages.size, "both turns are still in the Asha chat")
        }

    @Test
    fun `interrupts are answered while she listens, and limited per conversation`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                repeat(8) { send(Frame.Text("""{"type":"interrupt","at":"not a time"}""")) }
                readUntil(got) { it.ofType("interrupted").size == 5 }
                delay(300)
                hangUp(got)
            }

            assertEquals(5, got.ofType("interrupted").size, "five at once, the rest ignored")
            assertTrue(got.ofType("error").isEmpty(), "never an error: a phone over the limit simply isn't answered")
            val lines = logLines().map { it.formattedMessage }.filter { it.startsWith("live voice interrupt:") }
            assertEquals(5, lines.count { "outcome=already_listening" in it })
            assertEquals(3, lines.count { "outcome=limited" in it })
            assertTrue(lines.all { "lagMs=null" in it }, "a timestamp that doesn't parse is only left out")
        }

    @Test
    fun `frames are at most 64 KB both ways`() =
        testApplication {
            // the scripted voice's audio is the sentence's bytes, so a ~90 KB sentence needs two frames
            val live = LiveHarness(Harness())
            live.serve(this)
            val long = "Asha talks for a while. " + "la ".repeat(30_000).trim() + "."
            live.h.model.say(long)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("talk to me", endOfTurn = true))
                readUntil(got) { it.frames.filterIsInstance<ByteArray>().sumOf { a -> a.size } == long.length - 1 }

                send(Frame.Binary(true, ByteArray(64 * 1024 + 1)))
                val closed = readToClose(got)
                assertEquals(CloseReason.Codes.TOO_BIG.code, closed?.code)
                assertEquals("Frame is too big: ${64 * 1024 + 1}", closed?.message, "Ktor's own reason")
            }
            assertTrue(got.ofType("closing").isEmpty(), "1009 sends no closing frame")
            eventually {
                live.ears.sessions
                    .single()
                    .isClosed &&
                    live.voice.sessions
                        .single()
                        .isClosed
            }
            val lines = logLines().map { it.level.toString() + " " + it.formattedMessage }
            eventually { logLines().any { "live voice closed" in it.formattedMessage } }
            assertTrue(
                logLines().any { "live voice closed" in it.formattedMessage && "FrameTooBig" in it.formattedMessage },
                "the normal closed line, with the reason",
            )
            assertTrue(lines.none { it.startsWith("ERROR") }, "no error log")
            val audio = got.frames.filterIsInstance<ByteArray>()
            assertTrue(audio.all { it.size <= 64 * 1024 })
            assertTrue(audio.size > 2, "the long sentence was split")
            assertEquals(
                long.length - 1,
                audio.sumOf { it.size },
                "every byte arrives (the space between sentences aside)",
            )
        }

    @Test
    fun `a user with no voice allowance left is refused with the reset time`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.quota.addVoiceSeconds(live.userId, Clock.systemUTC().today(), 120)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                val closed = readToClose(got)

                assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closed?.code)
                assertEquals("assistant.quota_exceeded", closed?.message)
            }
            val closing = got.ofType("closing").single()
            assertEquals("assistant.quota_exceeded", closing.text("reason"))
            assertTrue(closing["retryAfterSeconds"]!!.jsonPrimitive.long in 1..86_400)
            assertTrue(live.ears.sessions.isEmpty(), "no provider session is opened")
        }

    @Test
    fun `the socket closes when the voice allowance runs out mid-conversation`() =
        testApplication {
            val live = LiveHarness(Harness(AssistantConfig(free = Limits(20, 3, 6))))
            live.serve(this)
            live.h.quota.addVoiceSeconds(live.userId, Clock.systemUTC().today(), 1)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                assertEquals(
                    2,
                    got
                        .ofType("ready")
                        .single()["voiceSecondsLeft"]!!
                        .jsonPrimitive.long,
                )
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.SpeechStarted)
                val closed =
                    withTimeout(8_000) {
                        // the user keeps talking, without ever finishing the turn
                        while (closeReason.isActive) {
                            ears.push(TranscriptionEvent.Interim("and another thing"))
                            delay(100)
                        }
                        closeReason.await()
                    }

                assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closed?.code)
                assertEquals("assistant.quota_exceeded", closed?.message)
            }
            val used = live.h.quota.voiceSeconds(live.userId, Clock.systemUTC().today())
            assertTrue(used <= 3, "never charged past the cap (was $used)")
        }

    @Test
    fun `the socket closes after the silence timeout`() =
        testApplication {
            val live = LiveHarness(Harness(AssistantConfig(liveSilence = Duration.ofMillis(600))))
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                val closed = readToClose(got)

                assertEquals(CloseReason.Codes.NORMAL.code, closed?.code)
                assertEquals("silence", closed?.message)
            }
            assertEquals("silence", got.ofType("closing").single().text("reason"))
        }

    @Test
    fun `Swahili is refused with a clear reason, so the phone uses clips and its own voice`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth(language = "sw")
                val closed = readToClose(got)

                assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closed?.code)
                assertEquals("assistant.language_not_supported", closed?.message)
            }
            assertEquals("assistant.language_not_supported", got.ofType("closing").single().text("reason"))
            assertTrue(got.ofType("ready").isEmpty())
            assertTrue(live.ears.sessions.isEmpty() && live.voice.sessions.isEmpty())
        }

    @Test
    fun `the agent token, a bad token and a missing auth frame are refused like on the main socket`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)

            for (token in listOf("agent-token", "forged", "revoked-token", "boom")) {
                val got = Received()
                phone().webSocket("/v1/assistant/voice/live") {
                    auth(token = token)
                    val closed = readToClose(got)

                    assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closed?.code, token)
                    assertEquals("unauthorized", closed?.message, token)
                }
                assertTrue(got.frames.isEmpty(), token)
            }
            phone().webSocket("/v1/assistant/voice/live") {
                send(Frame.Binary(true, byteArrayOf(1)))
                assertEquals("auth required", readToClose(Received())?.message)
            }
            assertTrue(live.ears.sessions.isEmpty())
            assertNull(
                live.h.memory.messages
                    .firstOrNull(),
            )
        }

    // ---- metering: speech only ---------------------------------------------------------------------------------

    @Test
    fun `an open mic with nobody speaking is not charged`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                repeat(15) {
                    send(Frame.Binary(true, ByteArray(60)))
                    delay(100)
                }
                hangUp(got)
            }
            assertEquals(
                15,
                live.ears.sessions
                    .single()
                    .frames.size,
                "the audio reached the transcriber",
            )
            assertEquals(0, voiceSeconds(live), "silence is free")
        }

    @Test
    fun `without timestamps the user's speech is charged by arrival, from the first word to the last`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.say("Ok.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.SpeechStarted)
                repeat(5) {
                    delay(500)
                    ears.push(TranscriptionEvent.Interim("still talking"))
                }
                delay(1_500) // a pause before the end of the turn is not speech
                ears.push(TranscriptionEvent.Final("still talking about money", endOfTurn = true))
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }
            assertEquals(
                2,
                voiceSeconds(live),
                "2 s from the first word to the last; voice activity before them and the 1.5 s pause are free " +
                    "(was ${voiceSeconds(live)})",
            )
        }

    @Test
    fun `Asha's playback is metered exactly`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.say("a".repeat(15_999) + ".") // 16,000 bytes of 8 kHz mulaw: 2 s
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("read me something", endOfTurn = true))
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                delay(2_400) // let the phone play it all: audio is charged as it plays
                hangUp(got)
            }
            assertEquals(16_000, got.frames.filterIsInstance<ByteArray>().sumOf { it.size })
            assertEquals(2, voiceSeconds(live))
            // the turn stored its totals before Asha's audio played; the 2 s arrive when the conversation ends
            val today = "${live.userId}:${Clock.systemUTC().today()}"
            eventually {
                live.h.memory.usage[today]
                    ?.get(1) == 2
            }
        }

    @Test
    fun `a long reply talked over after about a second charges about a second`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.say("a".repeat(159_999) + ".") // 20 s of 8 kHz mulaw
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("tell me a story", endOfTurn = true))
                readUntil(got) { it.frames.filterIsInstance<ByteArray>().sumOf { a -> a.size } == 160_000 }
                delay(1_000)
                assertTrue(got.ofType("reply_done").isEmpty(), "reply_done waits until the audio has played")
                // while her voice plays, voice activity alone could be her echo: the person's words stop her
                ears.push(TranscriptionEvent.SpeechStarted)
                delay(300)
                assertTrue(
                    got.ofType("interrupted").isEmpty(),
                    "voice activity alone does not stop her while she plays",
                )
                // "wait" is already written past in the first interim: settled, half a second, the person's
                ears.push(TranscriptionEvent.Interim("wait stop", AudioSpan(1.0, 1.5)))
                readUntil(got) { it.ofType("interrupted").isNotEmpty() && it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }
            assertEquals(
                false,
                got
                    .ofType("reply_done")
                    .single()["spoken"]!!
                    .jsonPrimitive.boolean,
                "talked over while it played",
            )
            val charged = voiceSeconds(live)
            assertTrue(charged in 1..2, "only what played before the barge-in is charged (was $charged)")
        }

    @Test
    fun `speech is metered on the transcriber's clock, not on when its events arrive`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model
                .say("Ok.")
                .say("Ok.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                // a burst: 5 s of speech reported all at once
                ears.push(
                    TranscriptionEvent.SpeechStarted,
                    TranscriptionEvent.Interim("one", AudioSpan(1.0, 1.4)),
                    TranscriptionEvent.Interim("one two three", AudioSpan(1.0, 3.5)),
                    TranscriptionEvent.Final("one two three four", endOfTurn = true, audio = AudioSpan(1.0, 6.0)),
                )
                readUntil(got) { it.ofType("reply_done").size == 1 }
                hangUp(got)
            }
            assertEquals(5, voiceSeconds(live), "the burst's 5 s of audio time")
        }

    @Test
    fun `a turn heard only as a final charges its duration`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.say("Ok.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(
                    TranscriptionEvent.Final("send Mum 500", endOfTurn = true, audio = AudioSpan(10.0, 12.0)),
                )
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }
            assertEquals(2, voiceSeconds(live))
        }

    // ---- silence, session, device waits ------------------------------------------------------------------------

    @Test
    fun `speech resets the silence timer`() =
        testApplication {
            val live = LiveHarness(Harness(AssistantConfig(liveSilence = Duration.ofMillis(800))))
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                val opened = System.nanoTime()
                repeat(6) {
                    ears.push(TranscriptionEvent.Interim("hmm"))
                    delay(300)
                }
                assertTrue(closeReason.isActive, "still open after 1.8 s of talking, with a 0.8 s silence timeout")
                val closed = readToClose(got)
                val seconds = (System.nanoTime() - opened) / 1e9

                assertEquals("silence", closed?.message)
                assertTrue(seconds >= 2.4, "closed only after the talking stopped (after $seconds s)")
            }
        }

    @Test
    fun `a session revoked before a turn closes the socket as unauthorized, without a closing frame`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.verifier.revoked = true
                live.ears.session().push(TranscriptionEvent.Final("what is my balance", endOfTurn = true))
                val closed = readToClose(got)

                assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closed?.code)
                assertEquals("unauthorized", closed?.message)
            }
            assertTrue(got.ofType("closing").isEmpty())
            assertTrue(
                live.h.model.requests
                    .isEmpty(),
                "a revoked session asks nothing",
            )
            assertTrue(
                live.h.memory.messages
                    .isEmpty(),
            )
        }

    @Test
    fun `the session is re-checked between turns, and fresh tokens on the socket keep it going`() =
        testApplication {
            val live = LiveHarness(Harness(AssistantConfig(liveSessionRecheck = Duration.ofMillis(300))))
            live.serve(this)
            live.h.model
                .call("searchContacts", """{"query":"mum"}""")
                .say("Still here.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                send(Frame.Text("""{"type":"auth","accessToken":"fresh-token","agentToken":"agent-2"}"""))
                delay(200)
                live.verifier.expired += "user-token" // the first token's 15 minutes are up
                delay(700)
                live.ears.session().push(TranscriptionEvent.Final("who is mum", endOfTurn = true))
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                assertEquals(
                    "agent-2",
                    live.h.tools.calls
                        .single()
                        .token,
                    "the tools act with the fresh agent token",
                )

                live.verifier.revoked = true
                val closed = readToClose(got)
                assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closed?.code)
                assertEquals("unauthorized", closed?.message)
            }
            assertTrue(
                live.ears.sessions
                    .single()
                    .isClosed &&
                    live.voice.sessions
                        .single()
                        .isClosed,
            )
        }

    @Test
    fun `a device tool round trip on the socket, and answers that match no question`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model
                .call("searchChats", """{"query":"december contribution"}""")
                .say("The chama agreed on 500 shillings.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("what did the chama agree", endOfTurn = true))
                readUntil(got) { it.ofType("tool_request").isNotEmpty() }
                val request = got.ofType("tool_request").single()
                assertEquals(
                    """{"query":"december contribution"}""",
                    request.text("arguments"),
                    "a JSON string, as on A2",
                )

                send(
                    Frame.Text(
                        """{"type":"tool_results","turnId":"${request.text(
                            "turnId",
                        )}","callId":"${request.text("callId")}",""" +
                            """"snippets":[{"chatId":"family","chatName":"Family","sender":"Amina",""" +
                            """"at":"2026-10-20T10:00:00Z","text":"500 each in December"}]}""",
                    ),
                )
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }

                send(Frame.Text("""{"type":"tool_results","turnId":"not-a-uuid","callId":"c1"}"""))
                readUntil(got) { it.ofType("error").size == 1 }
                send(Frame.Text("""{"type":"tool_results","turnId":"${UUID.randomUUID()}","callId":"c1"}"""))
                readUntil(got) { it.ofType("error").size == 2 }
                hangUp(got)
            }
            assertEquals("The chama agreed on 500 shillings.", got.ofType("reply").single().text("text"))
            assertEquals(
                listOf("request.malformed", "assistant.turn_not_found"),
                got.ofType("error").map { it.text("code") },
            )
            assertTrue(
                live.h.model.requests
                    .last()
                    .messages
                    .any { "500 each in December" in it.toString() },
            )
            assertTrue(
                live.h.model.requests
                    .all { it.purpose == ModelPurpose.VOICE },
                "the turn carries on after the phone's answer on the voice model too",
            )
        }

    @Test
    fun `a device tool the phone never answers ends its turn with an error, and the conversation goes on`() =
        testApplication {
            val live = LiveHarness(Harness(AssistantConfig(liveDeviceToolTimeout = Duration.ofMillis(400))))
            live.serve(this)
            live.h.model
                .call("searchChats")
                .say("Hello again.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("search my chats", endOfTurn = true))
                readUntil(got) { it.ofType("error").isNotEmpty() }
                assertEquals("assistant.turn_not_found", got.ofType("error").single().text("code"))

                ears.push(TranscriptionEvent.Final("hello", endOfTurn = true))
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }
            assertEquals("Hello again.", got.ofType("reply").single().text("text"))
        }

    // ---- failures ---------------------------------------------------------------------------------------------

    @Test
    fun `a provider dropping mid-conversation closes with model_unavailable`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Failed(IntegrationError.Unavailable("nova-3")))
                val closed = readToClose(got)

                assertEquals(CloseReason.Codes.INTERNAL_ERROR.code, closed?.code)
                assertEquals("assistant.model_unavailable", closed?.message)
            }
            assertEquals("assistant.model_unavailable", got.ofType("closing").single().text("reason"))
            assertTrue(
                live.voice.sessions
                    .single()
                    .isClosed,
            )
        }

    @Test
    fun `a provider down at opening refuses with model_unavailable`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.ears.unavailable = true
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                val closed = readToClose(got)

                assertEquals(CloseReason.Codes.INTERNAL_ERROR.code, closed?.code)
                assertEquals("assistant.model_unavailable", closed?.message)
            }
            assertTrue(got.ofType("ready").isEmpty())
            assertTrue(live.voice.sessions.isEmpty())
        }

    @Test
    fun `the text allowance running out on a spoken turn closes with quota_exceeded`() =
        testApplication {
            val live = LiveHarness(Harness(smallLimits(turns = 0)))
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("one more question", endOfTurn = true))
                val closed = readToClose(got)

                assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closed?.code)
                assertEquals("assistant.quota_exceeded", closed?.message)
            }
            assertTrue(
                got
                    .ofType("closing")
                    .single()["retryAfterSeconds"]!!
                    .jsonPrimitive.long > 0,
            )
        }

    @Test
    fun `a failed turn sends an error frame and the conversation goes on`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            // a refusal, not an outage: Asha is still available
            live.h.model
                .reject()
                .say("Back again.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("first try", endOfTurn = true))
                readUntil(got) { it.ofType("error").isNotEmpty() }
                ears.push(TranscriptionEvent.Final("second try", endOfTurn = true))
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }
            assertEquals("assistant.model_unavailable", got.ofType("error").single().text("code"))
            assertEquals("Back again.", got.ofType("reply").single().text("text"))
        }

    @Test
    fun `Asha down for maintenance says so in her own voice, then the call closes with assistant_unavailable`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.fail()
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("what's my balance", endOfTurn = true))
                val closed = readToClose(got)

                assertEquals(CloseReason.Codes.TRY_AGAIN_LATER.code, closed?.code)
                assertEquals("assistant.unavailable", closed?.message)
            }
            val line = "I'm down for maintenance at the moment. I'll let you know as soon as I'm back."
            assertEquals(
                listOf(line),
                live.voice.sessions
                    .single()
                    .spoken,
                "spoken by the voice, not the model",
            )
            assertEquals(line, got.ofType("reply").single().text("text"))
            assertTrue(got.frames.any { it is ByteArray }, "its audio reached the phone")
            val closing = got.ofType("closing").single()
            assertEquals("assistant.unavailable", closing.text("reason"))
            assertTrue(got.ofType("error").isEmpty(), "no error frame: the closing says it")
            assertEquals(setOf(live.userId), live.h.health.affected, "told once she is back")
        }

    @Test
    fun `QA - a spoken turn over the message limit is an error frame, not a session revoked close`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.say("Back again.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.Final("la ".repeat(2_000).trim(), endOfTurn = true))
                readUntil(got) { it.ofType("error").isNotEmpty() }
                ears.push(TranscriptionEvent.Final("short one", endOfTurn = true))
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }
            assertEquals("request.malformed", got.ofType("error").single().text("code"))
        }

    @Test
    fun `QA - a tool_results frame whose snippets are the wrong shape gets request malformed`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                send(
                    Frame.Text(
                        """{"type":"tool_results","turnId":"${UUID.randomUUID()}","callId":"c1","snippets":["text"]}""",
                    ),
                )
                readUntil(got) { it.ofType("error").isNotEmpty() }
                hangUp(got)
            }
            assertEquals("request.malformed", got.ofType("error").single().text("code"))
        }

    // ---- ending without leaks ---------------------------------------------------------------------------------

    @Test
    fun `hanging up mid-turn saves the turn, sends nothing more and closes both provider sessions`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val asked = CountDownLatch(1)
            val thinking = CountDownLatch(1)
            live.h.model.then {
                asked.countDown()
                thinking.await(5, TimeUnit.SECONDS)
                Resource.success(ModelResponse("Late answer.", emptyList(), ModelUsage(10, 5)))
            }
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("a slow question", endOfTurn = true))
                awaitLatch(asked)
                val closed = hangUp(got)
                assertEquals("ended", closed?.message)
            }
            thinking.countDown()
            eventually { live.h.memory.messages.size == 2 }

            assertEquals("closing", got.json.last().type(), "nothing after the closing frame")
            assertTrue(got.ofType("reply").isEmpty() && got.ofType("reply_done").isEmpty())
            assertTrue(
                live.ears.sessions
                    .single()
                    .isClosed &&
                    live.voice.sessions
                        .single()
                        .isClosed,
            )
            assertTrue(
                live.voice.sessions
                    .single()
                    .spoken
                    .isEmpty(),
                "the late answer is not spoken",
            )
        }

    @Test
    fun `a phone that drops without saying goodbye leaves no provider session open`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                close(CloseReason(CloseReason.Codes.GOING_AWAY, "tunnel"))
            }
            eventually {
                live.ears.sessions
                    .single()
                    .isClosed &&
                    live.voice.sessions
                        .single()
                        .isClosed
            }
        }

    @Test
    fun `a conversation cancelled from outside, or never run, still closes both provider sessions`() =
        runBlocking {
            fun conversation(): LiveConversation {
                val line =
                    LiveVoiceLine(
                        UserId.new(),
                        LiveVoiceStart("user-token", null, "en", true, null),
                        ScriptedEars.Session(),
                        RecordingVoice().Session(),
                        120,
                        120,
                        Duration.ofSeconds(30),
                        Duration.ofSeconds(60),
                        Duration.ofSeconds(30),
                        "luna",
                    )
                return LiveConversation(
                    line,
                    ask = { _, _, _ -> error("not asked") },
                    answerDevice = { _, _ -> error("not asked") },
                    meter = { Resource.success(100L) },
                    checkSession = { _, _ -> true },
                )
            }

            fun LiveConversation.isReleased() =
                (line.transcription as ScriptedEars.Session).isClosed &&
                    (line.speech as RecordingVoice.Session).isClosed

            val cancelled = conversation()
            coroutineScope {
                val running = async(start = CoroutineStart.UNDISPATCHED) { cancelled.run { } }
                delay(100)
                running.cancel()
            }
            assertTrue(cancelled.isReleased(), "cancelled while running")

            val neverRun = conversation()
            neverRun.release()
            assertTrue(neverRun.isReleased(), "released after a failed opening")

            val hungUp = conversation()
            val end =
                coroutineScope {
                    val running = async { hungUp.run { } }
                    hungUp.hangUp()
                    running.await()
                }
            assertEquals(LiveEnd.HungUp, end)
            assertTrue(hungUp.isReleased())
        }

    // ---- the agent token is the user's own --------------------------------------------------------------------

    @Test
    fun `a refresh with someone else's token, or an agent token as the access token, closes as unauthorized`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)

            for (refresh in listOf(
                """{"type":"auth","accessToken":"other-user-token"}""",
                """{"type":"auth","accessToken":"agent-token"}""",
                """{"type":"auth","accessToken":"fresh-token","agentToken":"other-agent"}""",
            )) {
                val got = Received()
                phone().webSocket("/v1/assistant/voice/live") {
                    auth()
                    readUntil(got) { it.ofType("ready").isNotEmpty() }
                    send(Frame.Text(refresh))
                    val closed = readToClose(got)

                    assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closed?.code, refresh)
                    assertEquals("unauthorized", closed?.message, refresh)
                }
                assertTrue(got.ofType("closing").isEmpty(), refresh)
            }
        }

    @Test
    fun `an agent token that isn't the user's own is refused at the opening`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth(agentToken = "other-agent")
                assertEquals("unauthorized", readToClose(got)?.message)
            }
            assertTrue(got.frames.isEmpty())
            assertTrue(live.ears.sessions.isEmpty())
        }

    @Test
    fun `voice activity with no words is never charged`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                repeat(4) {
                    ears.push(TranscriptionEvent.SpeechStarted) // a cough, a passing car
                    delay(1_000)
                }
                hangUp(got)
            }
            assertEquals(0, voiceSeconds(live))
        }

    @Test
    fun `repeated voice activity doesn't add to the transcriber's timed speech`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model.say("Ok.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                val ears = live.ears.session()
                ears.push(TranscriptionEvent.SpeechStarted, TranscriptionEvent.Interim("send", AudioSpan(0.2, 1.0)))
                delay(1_500)
                ears.push(
                    TranscriptionEvent.SpeechStarted,
                    TranscriptionEvent.Interim("send Mum five hundred", AudioSpan(0.2, 3.2)),
                    TranscriptionEvent.Final("send Mum five hundred", endOfTurn = true, audio = AudioSpan(0.2, 3.2)),
                )
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }
            assertEquals(3, voiceSeconds(live), "exactly the 3 s span the transcriber timed")
        }

    @Test
    fun `a tool_results with the wrong call id is malformed and the turn keeps waiting`() =
        testApplication {
            val live = LiveHarness(Harness())
            live.serve(this)
            live.h.model
                .call("searchChats")
                .say("Found it.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("search my chats", endOfTurn = true))
                readUntil(got) { it.ofType("tool_request").isNotEmpty() }
                val request = got.ofType("tool_request").single()
                val turnId = request.text("turnId")

                send(Frame.Text("""{"type":"tool_results","turnId":"$turnId","callId":"wrong","snippets":[]}"""))
                readUntil(got) { it.ofType("error").isNotEmpty() }
                send(Frame.Text("""{"type":"tool_results","turnId":"$turnId","callId":"${request.text("callId")}"}"""))
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                hangUp(got)
            }
            assertEquals("request.malformed", got.ofType("error").single().text("code"))
            assertEquals("Found it.", got.ofType("reply").single().text("text"))
        }

    @Test
    fun `a voice that never answers its flush still delivers reply_done and still closes on silence`() =
        testApplication {
            val live = LiveHarness(Harness(AssistantConfig(liveSilence = Duration.ofMillis(800))))
            live.voice.answersFlush = false
            live.serve(this)
            live.h.model.say("Here you are.")
            val got = Received()

            phone().webSocket("/v1/assistant/voice/live") {
                auth()
                readUntil(got) { it.ofType("ready").isNotEmpty() }
                live.ears.session().push(TranscriptionEvent.Final("give me something", endOfTurn = true))
                readUntil(got) { it.ofType("reply_done").isNotEmpty() }
                val closed = readToClose(got)

                assertEquals("silence", closed?.message)
            }
            assertEquals(
                true,
                got
                    .ofType("reply_done")
                    .single()["spoken"]!!
                    .jsonPrimitive.boolean,
            )
            assertEquals(listOf("Here you are."), got.ofType("reply").map { it.text("text") })
        }
}

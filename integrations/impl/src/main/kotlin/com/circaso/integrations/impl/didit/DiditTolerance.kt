package com.circaso.integrations.impl.didit

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement

// What a verification doesn't rest on must not make a whole decision unreadable: one warning of a new shape and nobody
// at all could be verified. Such an item is kept as one that says nothing, which is never taken as good: it hands
// nobody to a partner and sends a recovery to staff.

/** A list whose items [item] reads one by one; [unread] stands for each it can't, and for a list that is none. */
internal abstract class TolerantList<T : Any>(private val item: KSerializer<T>) : KSerializer<List<T>> {
    private val list = ListSerializer(item)
    override val descriptor: SerialDescriptor = list.descriptor

    protected abstract fun unread(element: JsonElement): T

    override fun deserialize(decoder: Decoder): List<T> {
        val element = (decoder as JsonDecoder).decodeJsonElement()
        if (element !is JsonArray) return listOf(unread(element))
        return element.map { readOrNull(item, it) ?: unread(it) }
    }

    override fun serialize(encoder: Encoder, value: List<T>) = list.serialize(encoder, value)
}

/** Nothing where [whole] can't read it. */
internal abstract class TolerantValue<T : Any>(private val whole: KSerializer<T>) : KSerializer<T?> {
    override val descriptor: SerialDescriptor = whole.nullable.descriptor

    override fun deserialize(decoder: Decoder): T? = readOrNull(whole, (decoder as JsonDecoder).decodeJsonElement())

    override fun serialize(encoder: Encoder, value: T?) = whole.nullable.serialize(encoder, value)
}

/** An unread warning keeps its risk where that can be read, else it is a risk nobody knows. */
internal object Warnings : TolerantList<Warning>(Warning.serializer()) {
    override fun unread(element: JsonElement) = Warning(readOrNull(RiskAlone.serializer(), element)?.risk.orEmpty())
}

/** An unread match is somebody nobody can name, never the person's own; a blocklist it does say is kept. */
internal object Matches : TolerantList<PersonMatch>(PersonMatch.serializer()) {
    override fun unread(element: JsonElement) =
        PersonMatch(isBlocklisted = readOrNull(BlocklistAlone.serializer(), element)?.isBlocklisted)
}

internal object ZoneNumbersIfRead : TolerantValue<ZoneNumbers>(ZoneNumbers.serializer())

internal object PersonMrzIfRead : TolerantValue<PersonMrz>(PersonMrz.serializer())

@Serializable
private data class RiskAlone(val risk: String = "")

@Serializable
private data class BlocklistAlone(
    @SerialName("is_blocklisted") val isBlocklisted: Boolean? = null,
)

/** The failure is dropped: its message can quote what was read. */
private fun <T> readOrNull(serializer: KSerializer<T>, element: JsonElement): T? =
    runCatching { diditJson.decodeFromJsonElement(serializer, element) }.getOrNull()

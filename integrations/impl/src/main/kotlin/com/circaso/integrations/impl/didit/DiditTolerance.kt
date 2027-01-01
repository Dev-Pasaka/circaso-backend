package com.circaso.integrations.impl.didit

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement

// The one place that looks at Didit's raw JSON, and only to read items one by one: a single warning of a new shape
// must not make a whole decision unreadable. What stands for an unread item is said in DiditPayloads.kt.

/** Reads each [item] by itself. For one it can't, or a list that is none, [unread] gets the [part] it still can. */
internal abstract class TolerantList<T : Any, P : Any>(
    private val item: KSerializer<T>,
    private val part: KSerializer<P>,
    private val unread: (P?) -> T,
) : KSerializer<List<T>> {
    private val list = ListSerializer(item)
    override val descriptor: SerialDescriptor = list.descriptor

    override fun deserialize(decoder: Decoder): List<T> {
        val element = (decoder as JsonDecoder).decodeJsonElement()
        if (element !is JsonArray) return listOf(unread(readOrNull(part, element)))
        return element.map { readOrNull(item, it) ?: unread(readOrNull(part, it)) }
    }

    override fun serialize(encoder: Encoder, value: List<T>) = list.serialize(encoder, value)
}

/** Nothing where [whole] can't read it. */
internal abstract class TolerantValue<T : Any>(private val whole: KSerializer<T>) : KSerializer<T?> {
    override val descriptor: SerialDescriptor = whole.nullable.descriptor

    override fun deserialize(decoder: Decoder): T? = readOrNull(whole, (decoder as JsonDecoder).decodeJsonElement())

    override fun serialize(encoder: Encoder, value: T?) = whole.nullable.serialize(encoder, value)
}

/** The failure is dropped: its message can quote what was read. */
private fun <T> readOrNull(serializer: KSerializer<T>, element: JsonElement): T? =
    runCatching { diditJson.decodeFromJsonElement(serializer, element) }.getOrNull()

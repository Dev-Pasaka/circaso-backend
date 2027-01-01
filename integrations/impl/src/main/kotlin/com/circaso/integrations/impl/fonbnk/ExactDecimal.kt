package com.circaso.integrations.impl.fonbnk

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonUnquotedLiteral
import java.math.BigDecimal

/**
 * An amount as the JSON number Fonbnk asks for, digit for digit and never through a `Double`. kotlinx-serialization has
 * no number type for a [BigDecimal], so its digits are written as an unquoted literal: the one place this package
 * touches a JSON element (`Rules.untypedPayloadAllowList`). Reading needs lenient JSON ([fonbnkJson]), which hands an
 * unquoted number over as its text.
 */
@OptIn(ExperimentalSerializationApi::class)
internal object ExactDecimal : KSerializer<BigDecimal> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("fonbnk.ExactDecimal", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: BigDecimal) {
        val json = encoder as? JsonEncoder ?: throw SerializationException("An exact decimal is written to JSON only")
        json.encodeJsonElement(JsonUnquotedLiteral(value.stripTrailingZeros().toPlainString()))
    }

    override fun deserialize(decoder: Decoder): BigDecimal =
        exactDecimalOrNull(decoder.decodeString()) ?: throw SerializationException("Not a decimal number")
}

/**
 * [text] as a number, or null. Bounded, because writing out something like `1E999999999` would take all the memory
 * there is.
 */
internal fun exactDecimalOrNull(text: String): BigDecimal? =
    text
        .trim()
        .takeIf { it.length <= MAX_LENGTH }
        ?.toBigDecimalOrNull()
        ?.takeIf { it.scale() in -MAX_SCALE..MAX_SCALE }

private const val MAX_LENGTH = 64
private const val MAX_SCALE = 64

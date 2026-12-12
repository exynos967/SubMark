package io.github.submark.core.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

private const val MAX_PLAIN_DECIMAL_CHARS = 80L

/** Match Room's plain representation without allocating the expanded decimal. */
internal fun plainDecimalLength(value: BigDecimal): Long {
    val scale = value.scale().toLong()
    val precision = value.precision().toLong()
    val sign = if (value.signum() < 0) 1L else 0L
    return sign + when {
        scale == 0L -> precision
        scale < 0L -> if (value.signum() == 0) 1L else precision - scale
        scale < precision -> precision + 1L
        else -> scale + 2L
    }
}

object BigDecimalSerializer : KSerializer<BigDecimal> {
    override val descriptor = PrimitiveSerialDescriptor("BigDecimal", PrimitiveKind.STRING)

    fun validate(value: BigDecimal) {
        if (plainDecimalLength(value) > MAX_PLAIN_DECIMAL_CHARS) throw SerializationException("Amount too long")
    }

    override fun serialize(encoder: Encoder, value: BigDecimal) {
        validate(value)
        encoder.encodeString(value.toPlainString())
    }

    override fun deserialize(decoder: Decoder): BigDecimal {
        val raw = decoder.decodeString()
        if (raw.length.toLong() > MAX_PLAIN_DECIMAL_CHARS) throw SerializationException("Amount too long")
        val value = raw.toBigDecimalOrNull() ?: throw SerializationException("Invalid amount")
        validate(value)
        return value
    }
}

object LocalDateSerializer : KSerializer<LocalDate> {
    override val descriptor = PrimitiveSerialDescriptor("LocalDate", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: LocalDate) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): LocalDate = LocalDate.parse(decoder.decodeString())
}

object LocalTimeSerializer : KSerializer<LocalTime> {
    override val descriptor = PrimitiveSerialDescriptor("LocalTime", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: LocalTime) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): LocalTime = LocalTime.parse(decoder.decodeString())
}

object InstantSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString())
}

typealias Money = @kotlinx.serialization.Serializable(with = BigDecimalSerializer::class) BigDecimal
typealias Day = @kotlinx.serialization.Serializable(with = LocalDateSerializer::class) LocalDate
typealias Time = @kotlinx.serialization.Serializable(with = LocalTimeSerializer::class) LocalTime
typealias Timestamp = @kotlinx.serialization.Serializable(with = InstantSerializer::class) Instant

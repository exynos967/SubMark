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

object BigDecimalSerializer : KSerializer<BigDecimal> {
    override val descriptor = PrimitiveSerialDescriptor("BigDecimal", PrimitiveKind.STRING)
    private const val MAX_LENGTH = 64

    fun validate(value: BigDecimal) {
        val scale = value.scale()
        if (scale !in -18..18 || value.precision() > 30) throw SerializationException("Amount outside supported precision")
        val digits = maxOf(1, value.precision() - scale)
        val fraction = if (scale > 0) scale + 1 else 0
        val sign = if (value.signum() < 0) 1 else 0
        if (digits + fraction + sign > MAX_LENGTH) throw SerializationException("Amount too long")
    }

    override fun serialize(encoder: Encoder, value: BigDecimal) {
        validate(value)
        // Preserve negative scale so a valid scientific value stays within the precision bound on re-import.
        encoder.encodeString(if (value.scale() < 0) value.toString() else value.toPlainString())
    }

    override fun deserialize(decoder: Decoder): BigDecimal {
        val raw = decoder.decodeString()
        if (raw.length > MAX_LENGTH) throw SerializationException("Amount too long")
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

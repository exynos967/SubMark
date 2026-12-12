package io.github.submark.core.model

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

class BigDecimalSerializerTest {
    @Test fun plainLengthIncludesSignPointAndPaddingWithoutScaleOverflow() {
        for (text in listOf("0", "-123", "0e8", "-12e3", "12.30", "0.12", "-0.0012", "0.000")) {
            val value = BigDecimal(text)
            assertThat(plainDecimalLength(value)).isEqualTo(value.toPlainString().length.toLong())
        }
        assertThat(plainDecimalLength(BigDecimal(BigInteger.ONE, Int.MIN_VALUE))).isEqualTo(2_147_483_649L)
        assertThat(plainDecimalLength(BigDecimal(BigInteger.ZERO, Int.MIN_VALUE))).isEqualTo(1L)
        assertThat(plainDecimalLength(BigDecimal(BigInteger.ONE.negate(), Int.MAX_VALUE))).isEqualTo(2_147_483_650L)
    }

    @Test fun validatesBeforeExpandingExponents() {
        for (text in listOf("1e100000", "1e-100000", "1e2147483648", "1e80", "-1e79", "1e-79", "0".repeat(81))) {
            assertThrows(SerializationException::class.java) {
                Json.decodeFromString(BigDecimalSerializer, "\"$text\"")
            }
        }
        for (text in listOf("1e100000", "1e-100000", "-1e-78", "9".repeat(81))) {
            assertThrows(SerializationException::class.java) {
                Json.encodeToString(BigDecimalSerializer, BigDecimal(text))
            }
        }
        for (text in listOf("1e79", "-1e78", "1e-78", "-1e-77", "9".repeat(80), "9".repeat(30) + "e18")) {
            val value = BigDecimal(text)
            val encoded = Json.encodeToString(BigDecimalSerializer, value)
            assertThat(Json.decodeFromString(BigDecimalSerializer, encoded).compareTo(value)).isEqualTo(0)
        }
    }
}

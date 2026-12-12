package io.github.submark.core.model

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigDecimal

class BigDecimalSerializerTest {
    @Test fun validatesBeforeExpandingExponents() {
        for (text in listOf("1e100000", "1e-100000", "1e2147483648", "1e19", "1e-19", "0".repeat(65), "9".repeat(31))) {
            assertThrows(SerializationException::class.java) {
                Json.decodeFromString(BigDecimalSerializer, "\"$text\"")
            }
        }
        assertThrows(SerializationException::class.java) {
            Json.encodeToString(BigDecimalSerializer, BigDecimal("1e100000"))
        }
        for (text in listOf("-1e-18", "1e18", "9".repeat(30) + "e18")) {
            val value = BigDecimal(text)
            val encoded = Json.encodeToString(BigDecimalSerializer, value)
            assertThat(Json.decodeFromString(BigDecimalSerializer, encoded)).isEqualTo(value)
        }
    }
}

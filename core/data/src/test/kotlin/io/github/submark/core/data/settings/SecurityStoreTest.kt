package io.github.submark.core.data.settings

import org.junit.Test
import org.junit.Assert.*
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.DataStore
import androidx.datastore.core.CorruptionException
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class SecurityStoreTest {
    @get:Rule val folder = TemporaryFolder(File("build"))

    // Android DataStore's rename-over-existing operation is unavailable on Windows JVMs.
    // Keep real file I/O for the independent security store and model preference replacement.
    private val prefs = object : DataStore<AppSettings> {
        override val data = MutableStateFlow(AppSettings())
        override suspend fun updateData(transform: suspend (AppSettings) -> AppSettings): AppSettings =
            transform(data.value).also { data.value = it }
    }

    private val clock = object : io.github.submark.core.data.time.TimeProvider {
        override fun now() = java.time.Instant.EPOCH
        override fun elapsedRealtimeMs() = 50_000L
        override fun zone() = java.time.ZoneOffset.UTC
        override fun today() = java.time.LocalDate.ofEpochDay(0)
    }

    private suspend fun read(block: suspend (SettingsRepository) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val lock = DataStoreFactory.create(serializer = SecuritySerializer, scope = scope, produceFile = { File(folder.root, "security") })
        try { block(DataStoreSettingsRepository(prefs, lock, clock)) } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun migratesOnceAndSurvivesDisplayCorruption() = runBlocking {
        val security = SecuritySettings(Base64.getEncoder().encodeToString(ByteArray(32)),
            Base64.getEncoder().encodeToString(ByteArray(16)), biometricEnabled = true, failedAttempts = 2)
        val serializer = AppSettingsSerializer(AppSettings())
        val legacy = java.io.ByteArrayOutputStream()
        serializer.writeTo(AppSettings(security = security), legacy)
        prefs.data.value = serializer.readFrom(legacy.toByteArray().inputStream())
        read { assertEquals(security, it.settings.first().security) }
        assertEquals(SecuritySettings(), prefs.data.value.security)
        prefs.data.value = try {
            serializer.readFrom("{".byteInputStream())
        } catch (_: CorruptionException) {
            AppSettings(security = SecuritySettings(recoveryRequired = true))
        }
        read { repository ->
            assertEquals(security, repository.settings.first().security)
            repository.update { AppSettings() }
            assertEquals(security, repository.settings.first().security)
        }
    }

    @Test fun migrationCapsAndPersistsLegacyPenalty() = runBlocking {
        val old = SecuritySettings(lockoutUntil = clock.now().plusSeconds(86_400))
        prefs.data.value = AppSettings(security = old)
        repeat(2) {
            read {
                val migrated = it.settings.first().security
                assertEquals(50_000L, migrated.lockoutStartedMs)
                assertEquals(clock.now().plusSeconds(30), migrated.lockoutUntil)
            }
        }
        assertEquals(25_000L, old.copy(lockoutUntil = clock.now().plusSeconds(5)).withMonotonicPenalty(clock).lockoutStartedMs)
        assertNull(old.copy(lockoutUntil = clock.now()).withMonotonicPenalty(clock).lockoutUntil)
    }

    @Test fun brokenOrMissingMigratedSecurityNeverOpensData() = runBlocking {
        read { assertFalse(it.settings.first().security.hasPasscode) }
        val file = File(folder.root, "security")
        assertTrue(file.delete())
        read { assertTrue(it.settings.first().security.recoveryRequired) }
        for (invalid in listOf("", "{}", "{", """{"passcodeHash":"broken"}""")) {
            file.writeText(invalid)
            read {
                val security = it.settings.first().security
                assertTrue(security.hasPasscode && security.recoveryRequired)
            }
        }
    }
}

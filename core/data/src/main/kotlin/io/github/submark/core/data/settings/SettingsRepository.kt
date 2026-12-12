package io.github.submark.core.data.settings

import io.github.submark.core.data.time.TimeProvider
import java.time.Duration
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

interface SettingsRepository {
    val settings: Flow<AppSettings>

    suspend fun updateSecurity(transform: (SecuritySettings) -> SecuritySettings) {
        update { it.copy(security = transform(it.security)) }
    }
    suspend fun update(transform: (AppSettings) -> AppSettings)
}

@Singleton
class DataStoreSettingsRepository @Inject constructor(
    private val dataStore: DataStore<AppSettings>,
    private val securityStore: DataStore<SecuritySettings?>,
    private val time: TimeProvider,
) : SettingsRepository {
    private val migration = Mutex()
    private var initialized = false

    private suspend fun initialize() = migration.withLock {
        if (initialized) return@withLock
        val preferences = dataStore.data.first()
        val legacy = preferences.security
        val stored = securityStore.data.first()
        if (stored == null) check(!preferences.securityMigrated)
        if (stored == null || (stored.lockoutUntil != null && stored.lockoutStartedMs == null)) {
            securityStore.updateData { (it ?: legacy).validated().withMonotonicPenalty(time) }
        }
        // Persist the independent copy before scrubbing legacy credentials.
        if (!preferences.securityMigrated || legacy != SecuritySettings()) {
            dataStore.updateData { it.copy(security = SecuritySettings(), securityMigrated = true) }
        }
        initialized = true
    }

    override val settings: Flow<AppSettings> = flow {
        initialize()
        combine(dataStore.data, securityStore.data) { prefs, security ->
            prefs.copy(security = checkNotNull(security))
        }.collect { emit(it) }
    }.catch { emit(AppSettings(security = SecuritySettings(recoveryRequired = true))) }

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        initialize()
        dataStore.updateData { transform(it).copy(security = SecuritySettings(), securityMigrated = true) }
    }

    override suspend fun updateSecurity(transform: (SecuritySettings) -> SecuritySettings) {
        initialize()
        securityStore.updateData { transform(checkNotNull(it)).validated() }
    }
}

val PIN_PENALTY: Duration = Duration.ofSeconds(30)

internal fun SecuritySettings.withMonotonicPenalty(time: TimeProvider): SecuritySettings {
    val until = lockoutUntil ?: return this
    if (lockoutStartedMs != null) return this
    val now = time.now()
    val remaining = Duration.between(now, until).coerceIn(Duration.ZERO, PIN_PENALTY)
    if (remaining.isZero) return copy(lockoutUntil = null)
    return copy(
        lockoutUntil = now.plus(remaining),
        lockoutStartedMs = time.elapsedRealtimeMs() - (PIN_PENALTY - remaining).toMillis(),
    )
}

private fun SecuritySettings.validated(): SecuritySettings = apply {
    require(!recoveryRequired && failedAttempts >= 0)
    if (passcodeHash == null) require(passcodeSalt == null && !biometricEnabled)
    else {
        require(java.util.Base64.getDecoder().decode(passcodeHash).size == 32)
        require(java.util.Base64.getDecoder().decode(requireNotNull(passcodeSalt)).size == 16)
    }
}

object SecuritySerializer : Serializer<SecuritySettings?> {
    override val defaultValue: SecuritySettings? = null
    private val json = Json { encodeDefaults = true }

    override suspend fun readFrom(input: InputStream): SecuritySettings {
        val text = input.readBytes().decodeToString(throwOnInvalidSequence = true)
        val fields = json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject
        require(fields.keys.containsAll(listOf("passcodeHash", "passcodeSalt", "biometricEnabled", "failedAttempts", "lockoutUntil")))
        return json.decodeFromString(SecuritySettings.serializer(), text).validated()
    }

    override suspend fun writeTo(t: SecuritySettings?, output: OutputStream) {
        output.write(json.encodeToString(SecuritySettings.serializer(), checkNotNull(t).validated()).encodeToByteArray())
    }
}

/** JSON file serializer. [defaultValue] is used when no file exists yet (first launch). */
class AppSettingsSerializer(
    override val defaultValue: AppSettings,
    private val json: Json = SettingsJson,
) : Serializer<AppSettings> {

    override suspend fun readFrom(input: InputStream): AppSettings {
        val text = input.readBytes().decodeToString()
        if (text.isBlank()) throw CorruptionException("empty settings")
        return try {
            json.decodeFromString(AppSettings.serializer(), text)
        } catch (e: SerializationException) {
            throw CorruptionException("unreadable settings", e)
        } catch (e: IllegalArgumentException) {
            throw CorruptionException("unreadable settings", e)
        }
    }

    override suspend fun writeTo(t: AppSettings, output: OutputStream) {
        output.write(json.encodeToString(AppSettings.serializer(), t).encodeToByteArray())
    }

    companion object {
        val SettingsJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }
    }
}

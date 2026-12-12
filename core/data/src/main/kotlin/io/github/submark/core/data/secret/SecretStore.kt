package io.github.submark.core.data.secret

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/** Credentials store. Keys come from `io.github.submark.core.model.SecretKeys`. Never part of exports. */
interface SecretStore {
    suspend fun get(key: String): String?
    suspend fun put(key: String, value: String)
    suspend fun remove(key: String)
    suspend fun removeAll(keys: Set<String>) {
        for (key in keys) remove(key)
    }
    suspend fun clear()
}

/**
 * Values are AES-256-GCM encrypted with a non-exportable Android Keystore key and kept in a JSON file
 * under `noBackupFilesDir`, which Android excludes from auto backup and device transfer.
 * If the key is lost (e.g. data copied to another device) values become unreadable and read as null.
 */
@Singleton
class KeystoreSecretStore @Inject constructor(
    @ApplicationContext private val context: Context,
) : SecretStore {
    private val mutex = Mutex()
    private val file: File get() = File(context.noBackupFilesDir, FILE_NAME)

    override suspend fun get(key: String): String? = mutex.withLock {
        try {
            val encoded = readAll()[key] ?: return@withLock null
            decrypt(encoded)
        } catch (e: IOException) {
            Log.w(TAG, "cannot read secrets", e)
            null
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "cannot decrypt secret", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "corrupt secret", e)
            null
        }
    }

    override suspend fun put(key: String, value: String) = mutex.withLock {
        val all = readAll()
        val encrypted = try {
            encrypt(value)
        } catch (e: GeneralSecurityException) {
            throw IOException("cannot encrypt secret", e)
        }
        writeAll(all + (key to encrypted))
    }

    override suspend fun remove(key: String) = removeAll(setOf(key))

    override suspend fun removeAll(keys: Set<String>) = mutex.withLock {
        val all = readAll()
        if (keys.any(all::containsKey)) writeAll(all - keys)
    }

    override suspend fun clear() = mutex.withLock {
        withContext(Dispatchers.IO) {
            Files.deleteIfExists(file.toPath())
            Unit
        }
    }

    private suspend fun readAll(): Map<String, String> = withContext(Dispatchers.IO) {
        if (Files.notExists(file.toPath())) return@withContext emptyMap()
        try {
            Json.decodeFromString(mapSerializer, Files.readAllBytes(file.toPath()).decodeToString(throwOnInvalidSequence = true))
        } catch (e: IllegalArgumentException) {
            throw IOException("invalid secret store", e)
        }
    }

    private suspend fun writeAll(values: Map<String, String>) = withContext(Dispatchers.IO) {
        val tmp = File.createTempFile(FILE_NAME, ".tmp", file.parentFile)
        try {
            tmp.outputStream().use {
                it.write(Json.encodeToString(mapSerializer, values).encodeToByteArray())
                it.fd.sync()
            }
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            Unit
        } finally {
            Files.deleteIfExists(tmp.toPath())
        }
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val payload = cipher.iv + cipher.doFinal(plain.encodeToByteArray())
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, payload, 0, IV_BYTES))
        return cipher.doFinal(payload, IV_BYTES, payload.size - IV_BYTES).decodeToString()
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "SecretStore"
        const val FILE_NAME = "secrets.json"
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "submark_secret_store"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        val mapSerializer = MapSerializer(String.serializer(), String.serializer())
    }
}

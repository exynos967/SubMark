package io.github.submark.feature.backup.data

import io.github.submark.core.model.ExportBundle
import kotlinx.serialization.Serializable

/**
 * The JSON descriptor stored on the server next to a backup payload. Written last so a backup
 * "counts" only once its manifest exists (atomic commit). Contains no credentials.
 */
@Serializable
data class BackupManifest(
    val manifestVersion: Int = 1,
    val exportVersion: Int = ExportBundle.CURRENT_VERSION,
    val createdAt: String, // ISO-8601 Instant
    val appVersion: String,
    val device: String,
    val payloadFileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val encrypted: Boolean,
    /** Present only when [encrypted]: PBKDF2 parameters + per-backup salt/nonce, hex-encoded. */
    val kdfName: String? = null,
    val kdfIterations: Int? = null,
    val kdfSaltHex: String? = null,
    val nonceHex: String? = null,
    val recordCounts: Map<String, Int> = emptyMap(),
) {
    internal fun params(): BackupCrypto.Params {
        require(kdfName == BackupCrypto.KDF_NAME)
        return BackupCrypto.Params.fromHex(requireNotNull(kdfIterations), requireNotNull(kdfSaltHex), requireNotNull(nonceHex))
    }

    internal fun validationFailure(requireEncryption: Boolean): BackupRunner.RestoreFailure? {
        if (manifestVersion !in 1..CURRENT_MANIFEST_VERSION) return BackupRunner.RestoreFailure.UnsupportedManifestVersion
        if (requireEncryption && !encrypted) return BackupRunner.RestoreFailure.EncryptionRequired
        if (sizeBytes > ExportImport.MAX_ARCHIVE) return BackupRunner.RestoreFailure.Dav(WebDavError.PayloadTooLarge)
        if (!ExportImport.isSafeFileName(payloadFileName) || sizeBytes < 1 ||
            (encrypted && runCatching { params() }.isFailure)
        ) return BackupRunner.RestoreFailure.InvalidManifest
        if (exportVersion > ExportBundle.CURRENT_VERSION) return BackupRunner.RestoreFailure.UnsupportedExportVersion(exportVersion)
        return null
    }

    // Length prefixes keep field boundaries unambiguous. Legacy manifests may omit version 1.
    internal fun aad(): ByteArray? {
        if (manifestVersion == 1) return null
        return listOf(manifestVersion, exportVersion, payloadFileName, createdAt, kdfName, kdfIterations, kdfSaltHex, nonceHex)
            .joinToString("") { "${it.toString().length}:$it" }.encodeToByteArray()
    }

    /** Manifest filename: `<payload>.manifest.json`. */
    fun manifestFileName(): String = "$payloadFileName.manifest.json"

    companion object {
        const val CURRENT_MANIFEST_VERSION = 2
        fun manifestNameFor(payloadFileName: String) = "$payloadFileName.manifest.json"
    }
}

/** Manifest plus the server-side slot it came from; the UI lists these newest first. */
data class RemoteBackup(
    val manifest: BackupManifest,
)

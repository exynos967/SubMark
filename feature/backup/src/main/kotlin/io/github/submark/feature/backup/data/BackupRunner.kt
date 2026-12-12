package io.github.submark.feature.backup.data

import android.content.Context
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.submark.core.data.backup.ExportService
import io.github.submark.core.data.network.AppInfo
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.DataResult
import io.github.submark.core.data.secret.SecretStore
import io.github.submark.core.data.time.TimeProvider
import io.github.submark.core.database.dao.BackupDao
import io.github.submark.core.model.BackupJob
import io.github.submark.core.model.BackupJobKind
import io.github.submark.core.model.BackupJobPhase
import io.github.submark.core.model.BackupProfile
import io.github.submark.core.model.ImportResult
import io.github.submark.core.model.RestoreMode
import io.github.submark.core.model.SecretKeys
import io.github.submark.core.model.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single-flight backup/restore pipeline (spec §2.4–2.5). Every phase transition is persisted as a
 * [BackupJob] so an interrupted run can be resumed and the UI can show "Recent Jobs".
 *
 * A backup is committed by writing its manifest last: the server only ever contains either nothing
 * or a complete payload+manifest pair.
 */
@Singleton
class BackupRunner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: BackupDao,
    private val session: io.github.submark.core.data.settings.AuthSession,
    private val dav: WebDavClient,
    private val export: ExportService,
    private val secrets: SecretStore,
    private val appInfo: AppInfo,
    private val time: TimeProvider,
    private val json: Json,
) {
    private val flight = Mutex()

    private suspend fun passwordFor(profile: BackupProfile): String? {
        val password = secrets.get(SecretKeys.webDavPassword(profile.id)) ?: return null
        val current = dao.getProfile(profile.id) ?: return null
        return password.takeIf {
            current.serverUrl == profile.serverUrl && current.remotePath == profile.remotePath &&
                current.username == profile.username
        }
    }

    /** True while a backup or restore is running; callers show "another operation is running" instead of launching. */
    val isBusy: Boolean get() = flight.isLocked

    private val stagingDir: File get() = File(context.filesDir, STAGING_DIR)
    private val photosDir: File get() = File(context.filesDir, PHOTOS_DIR)

    sealed interface Outcome {
        data object Busy : Outcome
        data object Canceled : Outcome
        data class Success(val job: BackupJob) : Outcome
        data class Failed(val job: BackupJob?, val error: BackupFailure) : Outcome
    }

    sealed interface BackupFailure {
        data class Dav(val error: WebDavError) : BackupFailure
        /** WebDAV password or encryption password not found in secure storage. */
        data object MissingPassword : BackupFailure
        data object MissingEncryptionPassword : BackupFailure
        /** Uploaded size differs from the staged file ("expected X, got Y"). */
        data class VerifyMismatch(val expected: Long, val actual: Long) : BackupFailure
        data object StagedMissing : BackupFailure
        data object PayloadTooLarge : BackupFailure
        data object MissingPhoto : BackupFailure
        data class Io(val message: String?) : BackupFailure
    }

    sealed interface RestoreFailure {
        data class Dav(val error: WebDavError) : RestoreFailure
        data object MissingPassword : RestoreFailure
        data object WrongEncryptionPassword : RestoreFailure
        data object EncryptionRequired : RestoreFailure
        data object InvalidManifest : RestoreFailure
        data object UnsupportedManifestVersion : RestoreFailure
        data class UnsupportedExportVersion(val version: Int) : RestoreFailure
        data class ChecksumMismatch(val expected: String, val actual: String) : RestoreFailure
        data class SizeMismatch(val expected: Long, val actual: Long) : RestoreFailure
        data class Import(val error: DataError) : RestoreFailure
        data class Io(val message: String?) : RestoreFailure
    }

    sealed interface RestoreOutcome {
        data object Busy : RestoreOutcome
        data class Success(val result: ImportResult) : RestoreOutcome
        data class Failed(val error: RestoreFailure) : RestoreOutcome
    }

    // ------------------------------------------------------------------ backup

    /**
     * Runs the full pipeline for [profile] unless another operation holds the single flight.
     * [jobId] resumes an interrupted job whose staged payload still exists.
     */
    suspend fun runBackup(profile: BackupProfile, jobId: String? = null): Outcome {
        return withContext(Dispatchers.IO) { backupLocked(profile, jobId) }
    }

    private suspend fun backupLocked(profile: BackupProfile, jobId: String?): Outcome {
        if (!flight.tryLock()) return Outcome.Busy
        try {
            val interrupted = jobId?.let { id ->
                if (!profile.automatic) return Outcome.Canceled
                dao.getUnfinishedJobs().firstOrNull { it.id == id && it.profileId == profile.id && it.kind == BackupJobKind.BACKUP }
                    ?: return Outcome.Failed(null, BackupFailure.StagedMissing)
            }
            var job = prepareBackupJob(profile, interrupted, time.now(), dao::upsertJob)
                ?: return Outcome.Failed(interrupted, BackupFailure.StagedMissing)
            suspend fun phase(p: BackupJobPhase, block: suspend () -> Unit) {
                job = job.copy(phase = p)
                dao.upsertJob(job)
                block()
            }

            val staged = job.stagedPayloadPath?.let(::File) ?: File(stagingDir, "payload-${job.id}.bin")
            val encryptedFile = File(stagingDir, "payload-${job.id}.enc.bin")
            return try {
                dao.upsertJob(job)
                val password = passwordFor(profile) ?: throw BackupException(BackupFailure.MissingPassword)
                val (root, rootError) = dav.rootUrl(profile)
                if (root == null) throw BackupException(BackupFailure.Dav(rootError!!))

                if (job.stagedPayloadPath == null) {
                    stagingDir.mkdirs()
                    val bundle = export.export()
                    staged.outputStream().use { ExportImport.write(export, bundle, photosDir, it) }
                    job = job.copy(stagedPayloadPath = staged.absolutePath)
                    dao.upsertJob(job)
                }
                if (!staged.isFile) throw BackupException(BackupFailure.StagedMissing)
                val params = if (profile.encrypt) BackupCrypto.Params(
                    salt = BackupCrypto.newSalt(), nonce = BackupCrypto.newNonce(),
                ) else null
                val size = staged.length() + if (params == null) 0 else 16
                if (size > ExportImport.MAX_ARCHIVE) throw PayloadTooLargeException()
                val now = time.now()
                val zip = staged.inputStream().use { it.read() == 'P'.code && it.read() == 'K'.code }
                val payloadName = payloadName(now, time.zone(), profile.encrypt, zip)
                val payloadUrl = root.newBuilder().addPathSegment(payloadName).build()
                val metadata = BackupManifest(
                    manifestVersion = BackupManifest.CURRENT_MANIFEST_VERSION,
                    createdAt = now.toString(), appVersion = appInfo.versionName, device = deviceName(),
                    payloadFileName = payloadName, sizeBytes = size, sha256 = "", encrypted = profile.encrypt,
                    kdfName = if (profile.encrypt) BackupCrypto.KDF_NAME else null,
                    kdfIterations = params?.iterations, kdfSaltHex = params?.saltHex(), nonceHex = params?.nonceHex(),
                )
                val payload = if (params == null) staged else encryptedFile
                if (params != null) {
                    val pass = secrets.get(SecretKeys.backupEncryption(profile.id))
                        ?: throw BackupException(BackupFailure.MissingEncryptionPassword)
                    phase(BackupJobPhase.ENCRYPTING) {
                        val plain = staged.readBytes()
                        val cipher = withContext(Dispatchers.Default) {
                            BackupCrypto.encrypt(plain, pass.toCharArray(), params, metadata.aad())
                        }
                        encryptedFile.writeBytes(cipher)
                    }
                }
                val manifest = metadata.copy(sha256 = sha256(payload))

                phase(BackupJobPhase.UPLOADING_PAYLOAD) {
                    dav.ensureCollections(profile, password)
                    dav.put(profile, password, payloadUrl, payload)
                }
                job = job.copy(bytes = payload.length(), remoteName = payloadName)
                dao.upsertJob(job)

                if (profile.verifyAfterUpload) {
                    phase(BackupJobPhase.VERIFYING_PAYLOAD) {
                        val (exists, size) = dav.propFind(profile, password, payloadUrl)
                        if (!exists || size == null || size != payload.length()) {
                            throw BackupException(BackupFailure.VerifyMismatch(payload.length(), size ?: -1))
                        }
                    }
                }

                phase(BackupJobPhase.COMMITTING_MANIFEST) {
                    dav.putText(profile, password, root.newBuilder().addPathSegment(manifest.manifestFileName()).build(),
                        json.encodeToString(BackupManifest.serializer(), manifest))
                }

                phase(BackupJobPhase.PRUNING) {
                    runCatching { prune(profile, password, root, now) }
                }

                job = job.copy(phase = BackupJobPhase.COMPLETED, finishedAt = time.now())
                dao.upsertJob(job)
                dao.updateRunStatus(profile.id, job.startedAt, time.now(), null)
                Outcome.Success(job)
            } catch (e: PayloadTooLargeException) {
                fail(profile, job, BackupFailure.PayloadTooLarge)
            } catch (e: MissingPhotoException) {
                fail(profile, job, BackupFailure.MissingPhoto)
            } catch (e: BackupException) {
                fail(profile, job, e.failure)
            } catch (e: WebDavException) {
                fail(profile, job, BackupFailure.Dav(e.error))
            } catch (e: kotlinx.coroutines.CancellationException) {
                job = job.copy(phase = BackupJobPhase.CANCELED, finishedAt = time.now())
                withContext(NonCancellable) { dao.upsertJob(job) }
                throw e
            } catch (e: Exception) {
                fail(profile, job, BackupFailure.Io(e.message))
            } finally {
                staged.delete()
                encryptedFile.delete()
            }
        } finally {
            flight.unlock()
        }
    }

    private suspend fun fail(profile: BackupProfile, job: BackupJob, failure: BackupFailure): Outcome {
        val failed = job.copy(phase = BackupJobPhase.FAILED, finishedAt = time.now(), error = failure.toString())
        dao.upsertJob(failed)
        dao.updateRunStatus(profile.id, failed.startedAt, null, failed.error)
        return Outcome.Failed(failed, failure)
    }

    internal suspend fun cleanStaging(): Set<String> = withContext(Dispatchers.IO) {
        flight.withLock {
            cleanOrphanStaging(stagingDir, dao.getUnfinishedJobs(), dao.getProfiles(), time.now(), dao::upsertJob)
        }
    }

    private suspend fun prune(profile: BackupProfile, password: String, root: okhttp3.HttpUrl, now: Instant) {
        val entries = dav.list(profile, password, root)
        val manifests = mutableListOf<Pair<String, Instant>>()
        entries.filter { it.name.endsWith(MANIFEST_SUFFIX) }.forEach { entry ->
            val payload = entry.name.removeSuffix(MANIFEST_SUFFIX)
            val created = runCatching {
                Instant.parse(
                    json.decodeFromString(BackupManifest.serializer(), dav.getText(profile, password, root.newBuilder().addPathSegment(entry.name).build())).createdAt
                )
            }.getOrNull() ?: return@forEach
            manifests += payload to created
        }
        val doomed = PrunePolicy.selectForDeletion(manifests, profile.keepCount, profile.keepDays, now)
        doomed.forEach { payload ->
            runCatching { dav.delete(profile, password, root.newBuilder().addPathSegment(payload).build()) }
            runCatching { dav.delete(profile, password, root.newBuilder().addPathSegment(payload + MANIFEST_SUFFIX).build()) }
        }
    }

    // ------------------------------------------------------------------ listing / verify / delete

    /** Remote manifests, newest first; corrupt entries are skipped. */
    suspend fun listRemote(profile: BackupProfile): DataResult<List<BackupManifest>> {
        val password = passwordFor(profile)
            ?: return DataResult.Failure(DataError.Network("missing password"))
        val (root, rootError) = dav.rootUrl(profile)
        if (root == null) return DataResult.Failure(DataError.Network(rootError.toString()))
        return listManifests(dav, profile, password, root, json)
    }

    sealed interface VerifyResult {
        data object Ok : VerifyResult
        data class SizeMismatch(val expected: Long, val actual: Long) : VerifyResult
        data class ChecksumMismatch(val expected: String, val actual: String) : VerifyResult
        data class Dav(val error: WebDavError) : VerifyResult
    }

    /** Quick verify: remote size vs manifest. Full verify also downloads and checks sha256. */
    suspend fun verifyRemote(profile: BackupProfile, manifest: BackupManifest, full: Boolean): VerifyResult {
        val password = passwordFor(profile) ?: return VerifyResult.Dav(WebDavError.MissingCredentials)
        val root = dav.rootUrl(profile).let { (url, err) -> url ?: return VerifyResult.Dav(err!!) }
        val payloadUrl = root.newBuilder().addPathSegment(manifest.payloadFileName).build()
        return try {
            if (!full) {
                val (exists, size) = dav.propFind(profile, password, payloadUrl)
                if (!exists || size == null) VerifyResult.SizeMismatch(manifest.sizeBytes, -1)
                else if (size != manifest.sizeBytes) VerifyResult.SizeMismatch(manifest.sizeBytes, size)
                else VerifyResult.Ok
            } else withContext(Dispatchers.IO) {
                val tmp = File.createTempFile("verify-", ".bin", context.cacheDir)
                try {
                    dav.get(profile, password, payloadUrl, tmp)
                    val actual = sha256(tmp)
                    if (actual != manifest.sha256) VerifyResult.ChecksumMismatch(manifest.sha256, actual) else VerifyResult.Ok
                } finally {
                    tmp.delete()
                }
            }
        } catch (e: WebDavException) {
            VerifyResult.Dav(e.error)
        }
    }

    /** Deletes payload + manifest of one remote backup. */
    suspend fun deleteRemote(profile: BackupProfile, manifest: BackupManifest): WebDavError? {
        val password = passwordFor(profile) ?: return WebDavError.MissingCredentials
        val root = dav.rootUrl(profile).let { (url, err) -> url ?: return err }
        return try {
            dav.delete(profile, password, root.newBuilder().addPathSegment(manifest.payloadFileName).build())
            dav.delete(profile, password, root.newBuilder().addPathSegment(manifest.manifestFileName()).build())
            null
        } catch (e: WebDavException) {
            e.error
        }
    }

    // ------------------------------------------------------------------ restore

    /**
     * Downloads, validates, decrypts and imports [manifest]. All validation happens before any
     * local write (see [ExportService.import]). [encryptionPassword] overrides the stored one
     * (user prompt when the secret is missing).
     */
    suspend fun restore(profile: BackupProfile, manifest: BackupManifest, mode: RestoreMode, encryptionPassword: String? = null): RestoreOutcome {
        return withContext(Dispatchers.IO) {
            val job = BackupJob(
                id = newId(), profileId = profile.id, kind = BackupJobKind.RESTORE,
                phase = BackupJobPhase.DOWNLOADING, startedAt = time.now(), remoteName = manifest.payloadFileName,
            )
            flight.restoreFlight(job, dao::upsertJob) {
                val result = try {
                    restoreJob(profile, manifest, mode, encryptionPassword, job)
                } catch (e: WebDavException) {
                    RestoreOutcome.Failed(RestoreFailure.Dav(e.error))
                } catch (e: java.io.IOException) {
                    RestoreOutcome.Failed(RestoreFailure.Io(e.message))
                } catch (e: CancellationException) {
                    withContext(NonCancellable) {
                        dao.upsertJob(job.copy(phase = BackupJobPhase.CANCELED, finishedAt = time.now()))
                    }
                    throw e
                }
                val success = result is RestoreOutcome.Success
                dao.upsertJob(job.copy(
                    phase = if (success) BackupJobPhase.COMPLETED else BackupJobPhase.FAILED,
                    finishedAt = time.now(), bytes = if (success) manifest.sizeBytes else 0L,
                ))
                result
            }
        }
    }

    private suspend fun restoreJob(
        profile: BackupProfile, manifest: BackupManifest, mode: RestoreMode, encryptionPassword: String?, job: BackupJob,
    ): RestoreOutcome {
        fun fail(error: RestoreFailure) = RestoreOutcome.Failed(error)
        manifest.validationFailure(profile.encrypt)?.let { return fail(it) }
        val password = passwordFor(profile) ?: return fail(RestoreFailure.MissingPassword)
        val (root, rootError) = dav.rootUrl(profile)
        if (root == null) return fail(RestoreFailure.Dav(rootError!!))
        val payloadUrl = root.newBuilder().addPathSegment(manifest.payloadFileName).build()
        val tmp = File.createTempFile("restore-", ".bin", context.cacheDir)
        try {
            dav.get(profile, password, payloadUrl, tmp)
            if (tmp.length() != manifest.sizeBytes) return fail(RestoreFailure.SizeMismatch(manifest.sizeBytes, tmp.length()))
            val actualSha = sha256(tmp)
            if (actualSha != manifest.sha256) return fail(RestoreFailure.ChecksumMismatch(manifest.sha256, actualSha))

            val payload = tmp.readBytes()
            val plain = if (!manifest.encrypted) payload else {
                dao.upsertJob(job.copy(phase = BackupJobPhase.DECRYPTING))
                val pass = encryptionPassword ?: secrets.get(SecretKeys.backupEncryption(profile.id))
                    ?: return fail(RestoreFailure.MissingPassword)
                try {
                    withContext(Dispatchers.Default) {
                        BackupCrypto.decrypt(payload, pass.toCharArray(), manifest.params(), manifest.aad())
                    }
                } catch (e: BackupCrypto.WrongPasswordException) {
                    return fail(RestoreFailure.WrongEncryptionPassword)
                }
            }
            val decoded = withContext(Dispatchers.Default) { ExportImport.decode(plain.inputStream(), export::decode) }
            val document = when (decoded) {
                is DataResult.Failure -> {
                    val error = decoded.error
                    return fail(if (error is DataError.Invalid && error.reason == io.github.submark.core.data.result.InvalidReason.UNSUPPORTED_EXPORT_VERSION) {
                        RestoreFailure.UnsupportedExportVersion(manifest.exportVersion)
                    } else RestoreFailure.Import(error))
                }
                is DataResult.Success -> decoded.value
            }
            dao.upsertJob(job.copy(phase = BackupJobPhase.RESTORING))
            if (!session.unlocked) return fail(RestoreFailure.Io("App locked"))
            return when (val imported = export.import(document.bundle, mode, photoBytes = document.photos)) {
                is DataResult.Failure -> fail(RestoreFailure.Import(imported.error))
                is DataResult.Success -> RestoreOutcome.Success(imported.value)
            }
        } finally {
            tmp.delete()
        }
    }

    /** Only callers that checked scheduling or an explicit user action may start fresh. */
    suspend fun resumeIfInterrupted(profile: BackupProfile, jobId: String? = null): Outcome? {
        if (!profile.automatic) return null
        val current = dao.getProfile(profile.id) ?: return Outcome.Canceled
        if (!current.automatic || current.wifiOnly != profile.wifiOnly || current.frequency != profile.frequency) {
            return Outcome.Canceled
        }
        val job = dao.getUnfinishedJobs().firstOrNull {
            it.profileId == profile.id && it.kind == BackupJobKind.BACKUP && (jobId == null || it.id == jobId) &&
                it.stagedPayloadPath?.let { path -> path.endsWith(".enc.bin") || File(path).isFile } == true
        } ?: return null
        return runBackup(profile, jobId = job.id)
    }

    // ------------------------------------------------------------------ helpers

    private class BackupException(val failure: BackupFailure) : Exception()

    companion object {
        const val STAGING_DIR = "backup-staging"
        const val PHOTOS_DIR = "photos"
        const val MANIFEST_SUFFIX = ".manifest.json"

        private val NAME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

        fun payloadName(at: Instant, zone: ZoneId, encrypted: Boolean, zip: Boolean = false): String =
            "submark-${NAME_FORMAT.format(at.atZone(zone))}${if (encrypted) ".bin" else if (zip) ".zip" else ".json"}"

        fun deviceName(): String = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ") { it.trim() }.ifBlank { "Android" }

        fun sha256Bytes(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        fun sha256(file: File): String = hex(MessageDigest.getInstance("SHA-256").let { digest ->
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                var read = input.read(buffer)
                while (read >= 0) {
                    if (read > 0) digest.update(buffer, 0, read)
                    read = input.read(buffer)
                }
            }
            digest.digest()
        })

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }
}

internal suspend fun Mutex.restoreFlight(
    job: BackupJob,
    save: suspend (BackupJob) -> Unit,
    block: suspend () -> BackupRunner.RestoreOutcome,
): BackupRunner.RestoreOutcome {
    if (!tryLock()) return BackupRunner.RestoreOutcome.Busy
    return try {
        save(job)
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        BackupRunner.RestoreOutcome.Failed(BackupRunner.RestoreFailure.Io(e.message))
    } finally {
        unlock()
    }
}

internal suspend fun listManifests(
    dav: WebDavClient, profile: BackupProfile, password: String, root: okhttp3.HttpUrl, json: Json,
): DataResult<List<BackupManifest>> = try {
    val manifests = dav.list(profile, password, root)
        .filter { it.name.endsWith(BackupRunner.MANIFEST_SUFFIX) }
        .mapNotNull { entry ->
            val text = dav.getText(profile, password, root.newBuilder().addPathSegment(entry.name).build())
            runCatching { json.decodeFromString(BackupManifest.serializer(), text) }.getOrNull()
        }
    DataResult.Success(manifests.sortedByDescending { it.createdAt })
} catch (e: WebDavException) {
    val error = if (e.error == WebDavError.PayloadTooLarge) {
        DataError.Invalid(io.github.submark.core.data.result.InvalidReason.PAYLOAD_TOO_LARGE)
    } else DataError.Network(e.error.toString())
    DataResult.Failure(error)
}

internal suspend fun cleanOrphanStaging(
    dir: File, jobs: List<BackupJob>, profiles: List<BackupProfile>, now: Instant, save: suspend (BackupJob) -> Unit,
): Set<String> {
    val automatic = profiles.filter { it.automatic }.mapTo(hashSetOf()) { it.id }
    val (active, canceled) = jobs.filter { it.kind == BackupJobKind.BACKUP }.partition { it.profileId in automatic }
    canceled.forEach { save(it.copy(phase = BackupJobPhase.CANCELED, finishedAt = now, stagedPayloadPath = null)) }
    cleanOrphans(dir, active)
    return active.filter { it.stagedPayloadPath != null }.mapTo(mutableSetOf()) { it.profileId }
}

internal fun cleanOrphans(dir: File, jobs: List<BackupJob>) {
    val keep = jobs.mapNotNull { job ->
        job.stagedPayloadPath?.let { if (it.endsWith(".enc.bin")) it.removeSuffix(".enc.bin") + ".bin" else it }
    }.toSet()
    dir.listFiles()?.filter { it.isFile && it.name.startsWith("payload-") && it.name.endsWith(".bin") &&
        it.absolutePath !in keep }?.forEach { it.delete() }
}

internal suspend fun prepareBackupJob(
    profile: BackupProfile,
    interrupted: BackupJob?,
    now: Instant,
    save: suspend (BackupJob) -> Unit,
): BackupJob? {
    if (interrupted != null) return migrateLegacyPayload(interrupted, now, save)
    return BackupJob(
        id = newId(), profileId = profile.id, kind = BackupJobKind.BACKUP,
        phase = BackupJobPhase.PREPARING, startedAt = now,
    )
}

/** Older versions persisted the encrypted upload path. Only plaintext can enter the pipeline. */
internal suspend fun migrateLegacyPayload(job: BackupJob, now: Instant, save: suspend (BackupJob) -> Unit): BackupJob? {
    val path = job.stagedPayloadPath?.takeIf { it.endsWith(".enc.bin") } ?: return job
    val encrypted = File(path)
    val plain = File(encrypted.parentFile, "payload-${job.id}.bin")
    val migrated = if (plain.isFile) {
        job.copy(stagedPayloadPath = plain.absolutePath)
    } else {
        job.copy(phase = BackupJobPhase.FAILED, finishedAt = now, stagedPayloadPath = null, error = "Missing staged plaintext")
    }
    save(migrated)
    encrypted.delete()
    return migrated.takeIf { it.phase != BackupJobPhase.FAILED }
}

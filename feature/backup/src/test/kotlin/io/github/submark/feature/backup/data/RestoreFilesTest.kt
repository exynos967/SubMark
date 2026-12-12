package io.github.submark.feature.backup.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.backup.safePhotoFile
import io.github.submark.core.data.backup.RESTORE_STAGING_DIR
import io.github.submark.core.model.BackupFrequency
import io.github.submark.core.model.BackupJob
import io.github.submark.core.model.BackupJobKind
import io.github.submark.core.model.BackupJobPhase
import io.github.submark.core.model.BackupProfile
import io.github.submark.core.model.ExportBundle
import io.github.submark.core.model.SubscriptionPhoto
import io.github.submark.feature.backup.ui.datamanage.clearBackupFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.time.Instant

class RestoreFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val now = Instant.EPOCH

    private fun document(vararg names: String): ExportImport.Outcome {
        val photos = names.map { SubscriptionPhoto(subscriptionId = "sub", fileName = it, createdAt = now) }
        return ExportImport.Outcome(
            ExportBundle(appVersion = "1", createdAt = now, subscriptionPhotos = photos),
            names.associateWith { "new".encodeToByteArray() },
        )
    }

    @Test fun clearRemovesAbandonedStagingAndRefusesToFollowPhotoRootLink() {
        val outside = temp.newFolder("outside")
        val privateFile = File(outside, "private").apply { writeText("keep") }
        val files = temp.newFolder("files")
        val stage = File(files, RESTORE_STAGING_DIR).apply { mkdir() }
        File(stage, "leftover").writeText("old")
        val dir = File(files, "photos")
        try {
            Files.createSymbolicLink(dir.toPath(), outside.toPath())
        } catch (e: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeNoException(e)
        }
        assertThat(safePhotoFile(dir, "private")).isNull()
        assertThat(ExportImport.hasPhotos(document("private").bundle, dir)).isFalse()
        assertThat(clearBackupFiles(files)).isTrue()
        assertThat(stage.exists()).isFalse()
        assertThat(privateFile.readText()).isEqualTo("keep")
    }

    @Test fun unsafeNamesNeverResolve() {
        val dir = temp.newFolder("photos")
        assertThat(safePhotoFile(dir, "../outside")).isNull()
    }

    @Test fun symlinkCannotExposeExternalPhoto() {
        val dir = temp.newFolder("photos")
        val outside = temp.newFile("private")
        try {
            Files.createSymbolicLink(File(dir, "photo").toPath(), outside.toPath())
        } catch (e: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeNoException(e)
        }
        assertThat(safePhotoFile(dir, "photo")).isNull()
        assertThat(ExportImport.hasPhotos(document("photo").bundle, dir)).isFalse()
    }

    private fun job(file: File) = BackupJob(
        id = "test", profileId = "profile", kind = BackupJobKind.BACKUP, phase = BackupJobPhase.UPLOADING_PAYLOAD,
        startedAt = now, stagedPayloadPath = file.absolutePath,
    )

    @Test fun startupCancelsManualAndDisabledJobsAndOnlyKeepsAutomaticPlaintext() = runTest {
        val active = BackupProfile(id = "active", name = "test", serverUrl = "https://example.org", username = "user", createdAt = now)
        val profiles = listOf(active, active.copy(id = "disabled", enabled = false),
            active.copy(id = "manual", frequency = BackupFrequency.MANUAL))
        val jobs = profiles.map { profile ->
            job(temp.newFile("payload-${profile.id}.bin")).copy(id = profile.id, profileId = profile.id)
        }
        val saved = mutableListOf<BackupJob>()
        val resumed = cleanOrphanStaging(temp.root, jobs, profiles, now) { saved += it }
        assertThat(resumed).containsExactly("active")
        assertThat(saved.map { it.id }).containsExactly("manual", "disabled")
        assertThat(saved.all { it.phase == BackupJobPhase.CANCELED && it.stagedPayloadPath == null && it.finishedAt == now }).isTrue()
        assertThat(temp.root.list()!!.toList()).containsExactly("payload-active.bin")
    }

    @Test fun startupKeepsOnlyResumablePlaintext() {
        val plain = temp.newFile("payload-test.bin")
        val legacy = temp.newFile("payload-test.enc.bin")
        val orphan = temp.newFile("payload-old.bin")
        cleanOrphans(temp.root, listOf(job(legacy)))
        assertThat(plain.exists()).isTrue()
        assertThat(legacy.exists()).isFalse()
        assertThat(orphan.exists()).isFalse()
        cleanOrphans(temp.root, emptyList())
        assertThat(plain.exists()).isFalse()
    }

    @Test fun legacyResumePersistsPlainPathAndNeverReusesCiphertext() = runTest {
        val plain = temp.newFile("payload-test.bin").apply { writeText("plain") }
        val cipher = temp.newFile("payload-test.enc.bin").apply { writeText("cipher") }
        val saved = mutableListOf<BackupJob>()
        val resumed = migrateLegacyPayload(job(cipher), now) { saved += it }!!
        assertThat(saved.single()).isEqualTo(resumed)
        assertThat(File(resumed.stagedPayloadPath!!).readText()).isEqualTo("plain")
        assertThat(migrateLegacyPayload(resumed, now) { error("already migrated") }).isEqualTo(job(plain))
    }

    @Test fun missingPlaintextNeverCreatesFreshJobForDisabledOrManualProfiles() = runTest {
        val disabled = BackupProfile(
            id = "profile", name = "test", serverUrl = "https://example.org", username = "user",
            enabled = false, createdAt = now,
        )
        for (profile in listOf(disabled, disabled.copy(enabled = true, frequency = BackupFrequency.MANUAL))) {
            assertThat(profile.automatic).isFalse()
            val cipher = temp.newFile("payload-test.enc.bin")
            val saved = mutableListOf<BackupJob>()
            val next = prepareBackupJob(profile, job(cipher), now) { saved += it }
            assertThat(next).isNull()
            assertThat(saved.single().phase).isEqualTo(BackupJobPhase.FAILED)
            assertThat(saved.single().stagedPayloadPath).isNull()
            assertThat(cipher.exists()).isFalse()
            val explicit = prepareBackupJob(profile, null, now) { error("unexpected migration") }
            assertThat(explicit!!.phase).isEqualTo(BackupJobPhase.PREPARING)
        }
    }

    @Test fun startupDoesNotSwallowCancellation() = runTest {
        val cancel = CancellationException("stop")
        assertThat(runCatching { attemptStartup { throw cancel } }.exceptionOrNull()).isSameInstanceAs(cancel)
    }
}

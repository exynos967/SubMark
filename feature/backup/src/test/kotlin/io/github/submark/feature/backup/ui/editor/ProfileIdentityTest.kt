package io.github.submark.feature.backup.ui.editor

import org.junit.Test
import org.junit.Assert.*
import io.github.submark.core.model.BackupProfile
import java.time.Instant

class ProfileIdentityTest {
    @Test fun changingTypedDestinationInvalidatesBothPasswordSources() {
        val form = ProfileEditorUiState(serverUrl = "https://example.org/dav", username = "me",
            password = "typed", hasStoredPassword = true)
        val equivalent = form.copy(serverUrl = "https://EXAMPLE.org:443/dav/")
        assertEquals("typed", form.editTarget(equivalent).password)
        for (next in listOf(form.copy(serverUrl = "https://other.org"), form.copy(remotePath = "other"), form.copy(username = "new"))) {
            val changed = form.editTarget(next)
            assertFalse(changed.hasStoredPassword)
            assertEquals("", changed.password)
        }
    }

    @Test fun changedUserHostPortOrCollectionRequiresNewPassword() {
        val old = BackupProfile(name = "dav", serverUrl = "https://EXAMPLE.org:443/dav/", username = "me", createdAt = Instant.EPOCH)
        val edit = ProfileEditorUiState(serverUrl = "https://example.org/dav", username = "me")
        assertTrue(edit.matches(old))
        assertFalse(edit.copy(username = "other").matches(old))
        assertFalse(edit.copy(remotePath = "other").matches(old))
        assertFalse(edit.copy(serverUrl = "https://example.org:9443/dav").matches(old))
        assertFalse(edit.copy(serverUrl = "https://other.org/dav").matches(old))
    }
}

package io.github.submark.feature.backup.ui.editor

import org.junit.Test
import org.junit.Assert.*
import io.github.submark.core.model.BackupProfile
import java.time.Instant

class ProfileIdentityTest {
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

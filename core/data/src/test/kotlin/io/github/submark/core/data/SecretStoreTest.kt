package io.github.submark.core.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.secret.KeystoreSecretStore
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class SecretStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = KeystoreSecretStore(context)
    private val file = File(context.noBackupFilesDir, "secrets.json")

    @Test fun brokenStoreIsNeverReplacedByReadOrMutation() = runTest {
        val damaged = """{"existing":"cipher","next":"""
        file.writeText(damaged)
        assertThat(store.get("existing")).isNull()
        assertThat(runCatching { store.put("other", "value") }.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(runCatching { store.remove("existing") }.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(file.readText()).isEqualTo(damaged)
    }

    @Test fun removalAtomicallyRetainsUnrelatedValuesAndClearIsIdempotent() = runTest {
        store.clear()
        store.remove("missing")
        assertThat(file.exists()).isFalse()
        file.writeText("""{"one":"A","two":"B","three":"C"}""")
        store.removeAll(setOf("one", "three"))
        assertThat(file.readText()).isEqualTo("""{"two":"B"}""")
        store.clear()
        store.clear()
        assertThat(file.exists()).isFalse()
    }

    @Test fun unreadableAndUndeletableStoreReportsFailure() = runTest {
        file.mkdir()
        File(file, "keep").writeText("existing")
        assertThat(runCatching { store.remove("missing") }.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(runCatching { store.clear() }.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(File(file, "keep").readText()).isEqualTo("existing")
    }
}

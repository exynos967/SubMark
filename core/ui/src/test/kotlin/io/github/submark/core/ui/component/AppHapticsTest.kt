package io.github.submark.core.ui.component

import org.junit.Test
import org.junit.Assert.*
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType

class AppHapticsTest {
    @Test fun disabledFeedbackNeverReachesDevice() {
        var calls = 0
        val device = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { calls++ }
        }
        device.whenEnabled(false)?.performHapticFeedback(HapticFeedbackType.LongPress)
        assertEquals(0, calls)
        device.whenEnabled(true)?.performHapticFeedback(HapticFeedbackType.LongPress)
        assertEquals(1, calls)
    }
}

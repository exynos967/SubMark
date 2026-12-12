package io.github.submark.core.data.settings

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class AuthSession @Inject constructor() {
    private val locked = MutableStateFlow(true)
    val state = locked.asStateFlow()
    val unlocked get() = !locked.value

    fun lock() { locked.value = true }
    fun unlock() { locked.value = false }
}

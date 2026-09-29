package com.bks.viewmodel.monitoring

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

internal data class AutomaticBookkeepingFeatureState(
    val enabled: Boolean = false,
    val writeInProgress: Boolean = false,
    val confirmationOverlayEnabled: Boolean = true,
    val confirmationOverlayWriteInProgress: Boolean = false
)

internal class AutomaticBookkeepingViewModel(
    enabled: Flow<Boolean>,
    confirmationOverlayEnabled: Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true),
    private val persistConfirmationOverlayEnabled: suspend (Boolean) -> Unit = {},
    private val persistEnabled: suspend (Boolean) -> Unit
) : ViewModel() {
    private val mutableState = MutableStateFlow(AutomaticBookkeepingFeatureState())
    val uiState: StateFlow<AutomaticBookkeepingFeatureState> = mutableState.asStateFlow()

    private val noticeChannel = Channel<String>(Channel.BUFFERED)
    val notices: Flow<String> = noticeChannel.receiveAsFlow()

    private var persistedEnabled = false
    private var pendingTarget: Boolean? = null

    init {
        viewModelScope.launch {
            confirmationOverlayEnabled.collect { enabled ->
                mutableState.value = mutableState.value.copy(confirmationOverlayEnabled = enabled)
            }
        }
    }

    init {
        viewModelScope.launch {
            enabled.collect { persisted ->
                persistedEnabled = persisted
                if (pendingTarget == persisted) pendingTarget = null
                mutableState.value = mutableState.value.copy(
                    enabled = pendingTarget ?: persisted,
                    writeInProgress = pendingTarget != null,
                    confirmationOverlayEnabled = mutableState.value.confirmationOverlayEnabled
                )
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (pendingTarget != null || enabled == mutableState.value.enabled) return
        pendingTarget = enabled
        mutableState.value = mutableState.value.copy(
            enabled = enabled,
            writeInProgress = true,
            confirmationOverlayEnabled = mutableState.value.confirmationOverlayEnabled
        )
        viewModelScope.launch {
            try {
                persistEnabled(enabled)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                if (pendingTarget == enabled) {
                    pendingTarget = null
                    mutableState.value = mutableState.value.copy(
                        enabled = persistedEnabled,
                        writeInProgress = false,
                        confirmationOverlayEnabled = mutableState.value.confirmationOverlayEnabled
                    )
                    noticeChannel.send("保存自动记账设置失败，请重试")
                }
            }
        }
    }

    fun setConfirmationOverlayEnabled(enabled: Boolean) {
        if (mutableState.value.confirmationOverlayWriteInProgress ||
            mutableState.value.confirmationOverlayEnabled == enabled) return
        val previous = mutableState.value.confirmationOverlayEnabled
        mutableState.value = mutableState.value.copy(
            confirmationOverlayEnabled = enabled,
            confirmationOverlayWriteInProgress = true
        )
        viewModelScope.launch {
            try {
                persistConfirmationOverlayEnabled(enabled)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                mutableState.value = mutableState.value.copy(confirmationOverlayEnabled = previous)
                noticeChannel.send("保存弹框设置失败，请重试")
            } finally {
                mutableState.value = mutableState.value.copy(confirmationOverlayWriteInProgress = false)
            }
        }
    }
}

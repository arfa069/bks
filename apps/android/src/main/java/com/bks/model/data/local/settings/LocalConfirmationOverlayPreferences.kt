package com.bks.model.data.local.settings

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A local presentation preference; it does not change the ledger schema or sync contract. */
internal class LocalConfirmationOverlayPreferences(context: Context) {
    private val preferences = context.getSharedPreferences("confirmation_overlay", Context.MODE_PRIVATE)
    private val mutableEnabled = MutableStateFlow(preferences.getBoolean("enabled", true))
    val enabled = mutableEnabled.asStateFlow()
    private val writeMutex = Mutex()

    suspend fun setEnabled(value: Boolean) = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            check(preferences.edit().putBoolean("enabled", value).commit())
            mutableEnabled.value = value
        }
    }
}

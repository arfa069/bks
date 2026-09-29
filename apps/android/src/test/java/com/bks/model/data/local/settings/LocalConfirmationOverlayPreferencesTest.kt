package com.bks.model.data.local.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalConfirmationOverlayPreferencesTest {
    @Test
    fun settingDefaultsOnAndSurvivesRepositoryRecreation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("confirmation_overlay", Context.MODE_PRIVATE).edit().clear().commit()
        val first = LocalConfirmationOverlayPreferences(context)
        assertTrue(first.enabled.value)
        first.setEnabled(false)
        assertFalse(LocalConfirmationOverlayPreferences(context).enabled.value)
    }
}

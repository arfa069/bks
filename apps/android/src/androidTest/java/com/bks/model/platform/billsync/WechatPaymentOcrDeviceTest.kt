package com.bks.model.platform.billsync

import android.accessibilityservice.AccessibilityService
import android.graphics.BitmapFactory
import android.view.accessibility.AccessibilityEvent
import androidx.test.platform.app.InstrumentationRegistry
import com.bks.model.domain.billsync.BillPageParser
import com.bks.model.domain.ledger.PaymentSource
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional local fixture probe: no UI interaction, repository calls or original-text logging. */
class WechatPaymentOcrDeviceTest {
    @Test
    fun privateScreenshotFixtureProducesExpectedTransactionWithoutPersistence() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val fixtureName = arguments.getString("ocrFixtureName")
        assumeTrue("Supply a private cache fixture explicitly", fixtureName != null)
        require(fixtureName!!.matches(Regex("[a-zA-Z0-9_-]+\\.png")))
        val fixture = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, fixtureName)
        assumeTrue("Private fixture is not installed", fixture.isFile)
        val bitmap = requireNotNull(BitmapFactory.decodeFile(fixture.absolutePath))
        val ocr = BillBackfillOcr(object : AccessibilityService() {
            override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
            override fun onInterrupt() = Unit
        })
        val text = ocr.recognizeBitmap(bitmap)
        assertNotNull("recognizer_unavailable", text)
        val result = WechatPaymentOcr().read(1, 1, { true }) { _, _ -> text }
        assertEquals("OCR structure", null, result.failureDetail)
        val entry = BillPageParser().parse(requireNotNull(result.text), "2026-01-01 12:00", PaymentSource.WECHAT).single()
        assertEquals(arguments.getString("expectedAmountMinor")!!.toLong(), entry.amountMinor)
        val expectedMerchant = requireNotNull(arguments.getString("expectedMerchant"))
        assertTrue("merchant_match", entry.merchantTitle == expectedMerchant)
    }
}

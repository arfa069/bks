package com.bks.model.platform.billsync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WechatPaymentOcrTest {
    @Test
    fun validFirstReadReturnsImmediatelyAndDoesNotRepeatForTheSamePage() = runTest {
        val ocr = WechatPaymentOcr()
        var calls = 0
        val read: suspend (Int, () -> Boolean) -> String? = { _, _ -> calls++; RESULT }
        assertEquals(RESULT, ocr.read(1, 9, { true }, read).text)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals("wechat_ocr_attempts_exhausted", ocr.read(1, 9, { true }, read).reason)
        assertEquals(1, calls)
        assertEquals(RESULT, ocr.read(2, 9, { true }, read).text)
    }

    @Test
    fun incompleteResultsRetryOnlyThreeTimesAndCannotPassGenericFieldParser() = runTest {
        val ocr = WechatPaymentOcr()
        var calls = 0
        val result = ocr.read(1, 9, { true }) { _, _ ->
            calls++
            "支付成功\n商户：测试商户\n￥2.99" // Missing the dedicated result-page structure.
        }
        assertEquals(3, calls)
        assertEquals("wechat_ocr_no_result", result.reason)
        assertNull(result.text)
    }

    @Test
    fun inflightRequestsCoalesceAndStaleResultsAreDiscarded() = runTest {
        val ocr = WechatPaymentOcr()
        val ready = CompletableDeferred<String?>()
        var current = true
        val first = async { ocr.read(1, 9, { current }) { _, _ -> ready.await() } }
        runCurrent()
        assertEquals("wechat_ocr_in_flight", ocr.read(1, 9, { true }) { _, _ -> error("must not capture") }.reason)
        current = false
        ready.complete(RESULT)
        assertEquals("wechat_ocr_stale", first.await().reason)
    }

    @Test
    fun unavailableProtectedOrTimedOutScreenshotDoesNotCreateAResult() = runTest {
        assertEquals("wechat_ocr_no_result", WechatPaymentOcr().read(1, 9, { true }) { _, _ -> null }.reason)
        assertEquals("wechat_ocr_no_result", WechatPaymentOcr().read(1, 9, { true }) { _, _ -> awaitCancellation() }.reason)
    }

    @Test
    fun cancellationReleasesSingleFlightForTheNextPage() = runTest {
        val ocr = WechatPaymentOcr()
        val first = async { ocr.read(1, 9, { true }) { _, _ -> awaitCancellation() } }
        runCurrent()
        first.cancel()
        first.join()
        assertEquals(RESULT, ocr.read(2, 9, { true }) { _, _ -> RESULT }.text)
    }

    @Test
    fun knownSuccessIconNoiseIsNormalizedButNegativeAndArbitraryPrefixesAreRejected() = runTest {
        for (heading in listOf("0支付成功", "0 支付成功", "。支付成功", "。 支付成功")) {
            assertEquals(RESULT, WechatPaymentOcr().read(1, 9, { true }) { _, _ ->
                RESULT.replace("支付成功", heading)
            }.text)
        }
        for (heading in listOf("未支付成功", "不支付成功", "100支付成功", "聊天支付成功")) {
            assertNull(WechatPaymentOcr().read(1, 9, { true }) { _, _ -> RESULT.replace("支付成功", heading) }.text)
        }
    }

    @Test
    fun omittedCurrencyGlyphRequiresOneExactDecimalInCompleteResultLayout() = runTest {
        val recognized = "0支付成功\n测试商户\n2.99\n摇一摇，有优惠\n返回商家"
        val expected = "支付成功\n测试商户\n￥2.99\n摇一摇，有优惠\n返回商家"
        assertEquals(expected, WechatPaymentOcr().read(1, 9, { true }) { _, _ -> recognized }.text)
        for (text in listOf(
            recognized.replace("2.99", "299"),
            recognized.replace("2.99", "2.99\n3.99"),
            recognized.replace("2.99", "$2.99"),
            recognized.replace("2.99", "€\n2.99"),
            recognized.replace("返回商家", "完成"),
            recognized.replace("测试商户\n", ""),
            recognized.replace("0支付成功", "未支付成功")
        )) {
            assertNull(WechatPaymentOcr().read(1, 9, { true }) { _, _ -> text }.text)
        }
    }

    private companion object {
        const val RESULT = "支付成功\n测试商户\n￥2.99\n返回商家"
    }
}

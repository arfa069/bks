package com.bks.model.domain.billsync

import com.bks.model.domain.billsync.BillSyncFailureReason
import com.bks.model.domain.billsync.BillSyncPipeline
import com.bks.model.domain.billsync.BillSyncResult
import com.bks.model.domain.billsync.FALLBACK_MERCHANT_TITLE
import com.bks.model.domain.ledger.CaptureReason
import com.bks.model.domain.ledger.ConfidenceState
import com.bks.model.domain.ledger.PaymentSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class BillSyncPipelineTest {
    private val pipeline = BillSyncPipeline(captureTimeFormatter = { "2026-08-21 10:00" })

    @Test
    fun capturePreservesPaymentSourceWithoutRawTextOrAccount() {
        val result = sync("支付成功\n¥35.90\n商户：社区便利店\n交易时间 2026-08-21 09:12")
        val entry = result.createdEntries.single()

        assertTrue(result.recognized)
        assertEquals(PaymentSource.ALIPAY, entry.source)
        assertTrue(entry.parsedFieldsText.orEmpty().contains("来源=支付宝"))
        assertEquals(CaptureReason.ACCESSIBILITY_AUTO, entry.captureReason)
        assertEquals(ConfidenceState.NEEDS_REVIEW, entry.confidence)
        assertNull(entry.fundingAccountLabel)
        assertNull(entry.fundingAccountId)
        assertNull(entry.evidenceSummary)
    }

    @Test
    fun fallbackMerchantRemainsPendingWithReviewNote() {
        val entry = sync("收款成功\n¥12.00\n交易单号 123").createdEntries.single()

        assertEquals(FALLBACK_MERCHANT_TITLE, entry.merchantTitle)
        assertTrue(entry.note != null)
    }

    @Test
    fun repeatedCandidateCreatesANewPendingEntry() {
        val first = sync("支付成功\n¥35.90\n商户：社区便利店\n交易时间 2026-08-21 09:12")
            .createdEntries.single()
        val second = pipeline.sync(
            pageText = "支付成功\n¥35.90\n商户：社区便利店\n交易时间 2026-08-21 09:12",
            capturedAtEpochMillis = NOW + 31_000,
            paymentSource = PaymentSource.ALIPAY
        ).createdEntries.single()

        assertTrue(first.id != second.id)
    }

    @Test
    fun unrelatedPageCreatesNothing() {
        val result = sync("聊天内容\n¥35.90")

        assertFalse(result.recognized)
        assertTrue(result.createdEntries.isEmpty())
        assertEquals(BillSyncFailureReason.CompletedStatusMissing, result.failureReason)
    }

    @Test
    fun supportedSeparatorsAndSecondsPreserveTransactionTime() {
        listOf(
            "2026/08/19 10:20:30",
            "2026.08.19 10:20:30",
            "2026年8月19日 10:20:30",
            "2026-08-19 10:20:30"
        ).forEach { time ->
            val entry = sync("支付成功\n￥12.34\n商户：测试便利店\n交易时间 $time")
                .createdEntries.single()
            assertEquals(
                LocalDateTime.of(2026, 8, 19, 10, 20, 30)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                entry.transactionTimeEpochMillis
            )
        }
    }

    @Test
    fun absentTimeFallsBackButInvalidDateDoesNot() {
        assertEquals(
            LocalDateTime.of(2026, 8, 21, 10, 0)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            sync("支付成功\n￥12.34\n商户：测试便利店").createdEntries.single()
                .transactionTimeEpochMillis
        )
        val invalid = sync("支付成功\n￥12.34\n商户：测试便利店\n交易时间 2026-02-30 10:20")
        assertFalse(invalid.recognized)
        assertEquals(BillSyncFailureReason.TransactionTimeInvalid, invalid.failureReason)
        assertEquals(
            BillSyncFailureReason.TransactionTimeInvalid,
            sync("支付成功\n￥12.34\n商户：测试便利店\n交易时间 未知").failureReason
        )
    }

    private fun sync(pageText: String): BillSyncResult = pipeline.sync(
        pageText = pageText,
        capturedAtEpochMillis = NOW,
        paymentSource = PaymentSource.ALIPAY
    )

    private companion object {
        const val NOW = 1_755_741_600_000L
    }
}

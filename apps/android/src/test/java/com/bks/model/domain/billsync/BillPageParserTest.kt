package com.bks.model.domain.billsync

import com.bks.model.domain.billsync.BillPageParser
import com.bks.model.domain.billsync.BillSyncFailureReason
import com.bks.model.domain.billsync.FALLBACK_MERCHANT_TITLE
import com.bks.model.domain.billsync.ParsedBillEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BillPageParserTest {
    @Test
    fun compactWechatResultRecognizesMerchantAndSplitCurrencyOnFirstRead() {
        listOf("￥3.99", "¥\n3.99").forEach { price ->
            val text = "支付成功\n美团\n$price\n摇一摇，有优惠\n返回商家"
            val result = BillSyncPipeline().sync(text, 1_790_935_000_000L, com.bks.model.domain.ledger.PaymentSource.WECHAT)
            assertTrue(result.recognized)
            assertEquals(399L, result.createdEntries.single().amountMinor)
            assertEquals("美团", result.createdEntries.single().merchantTitle)
            assertTrue(!result.merchantMissing)
            assertEquals(com.bks.model.domain.ledger.PaymentSource.WECHAT, result.createdEntries.single().source)
            assertTrue(parser.parse(text, FALLBACK_TIME).isEmpty())
        }
    }

    @Test
    fun compactWechatResultRequiresSuccessMerchantUniqueAmountAndReturnAction() {
        listOf(
            "支付成功\n￥3.99\n返回商家",
            "支付成功\n美团\n￥3.99",
            "支付中\n美团\n￥3.99\n返回商家",
            "支付成功\n美团\n￥3.99\n￥9.99\n返回商家",
            "返回商家\n支付成功\n美团\n￥3.99",
            "支付成功\n摇一摇，有优惠\n￥3.99\n返回商家"
        ).forEach { text ->
            assertTrue(text, parser.parse(text, FALLBACK_TIME, com.bks.model.domain.ledger.PaymentSource.WECHAT).isEmpty())
        }
    }

    @Test
    fun wechatPaymentResultAndChatSummaryStayDistinct() {
        val parser = BillPageParser()
        val payment = parser.parse(
            "微信支付\n支付成功\n￥12.34\n商户：测试便利店\n交易时间 2026-09-29 12:30",
            FALLBACK_TIME
        )
        assertEquals(1234L, payment.single().amountMinor)
        assertTrue(parser.parse(
            "微信支付\n测试便利店 付款成功￥12.34 2小时前\n点击查看消息",
            FALLBACK_TIME
        ).isEmpty())
    }
    private val parser = BillPageParser()

    @Test fun detailHeaderMerchantPrecedesAccessibleAmountAndWinsOverPaymentControls() {
        val entry = parse("返回\n账单详情\n全部账单\n\ue642\n肯德基（测试咖啡店）\n支出9.7元\n交易成功\n" +
            "管理极速付款\n极速付款\n支付时间\n2026-09-11 08:15:00\n付款方式\n上海银行信用购").single()
        assertEquals("肯德基（测试咖啡店）", entry.merchantTitle)
        assertEquals(970L, entry.amountMinor)
        assertTrue(!entry.merchantTitleFromFallback)
    }

    @Test fun incompleteDetailHeaderDoesNotUsePaymentManagementAsMerchant() {
        val entry = parse("账单详情\n支出9.7元\n交易成功\n管理极速付款\n极速付款\n付款方式\n上海银行信用购").single()
        assertTrue(entry.merchantTitleFromFallback)
    }

    @Test
    fun recognizesGenericOutflowAndExtractsMerchant() {
        val entry = parse("支付成功\n¥35.90\n商户：社区便利店\n交易时间 2026-08-21 09:12").single()

        assertEquals("社区便利店", entry.merchantTitle)
        assertEquals(3_590L, entry.amountMinor)
        assertEquals("支出", entry.transactionKindLabel)
        assertEquals("2026-08-21 09:12", entry.transactionTimeText)
    }

    @Test
    fun recognizesGenericInflowAndFallsBackMerchant() {
        val entry = parse("收款成功\n12.00元\n交易单号 20260821001").single()

        assertEquals(FALLBACK_MERCHANT_TITLE, entry.merchantTitle)
        assertEquals("收入", entry.transactionKindLabel)
        assertTrue(entry.merchantTitleFromFallback)
    }

    @Test
    fun extractsStandaloneMerchantFromAlipayResult() {
        val telecom = parse(
            "回首页\n完成\n支付成功￥4.99\n支付成功\n4.99\n中国电信\n￥4.99\n交易方式\n花呗"
        ).single()
        val restaurant = parse(
            "回首页\n完成\n支付成功￥49.98\n支付成功\n49.98\n珍友缘\n￥50.00\n" +
                "点击给商家对账\n交易方式\n支付遇财神\n花呗\n-￥0.02"
        ).single()

        assertEquals("中国电信", telecom.merchantTitle)
        assertEquals("珍友缘", restaurant.merchantTitle)
        assertEquals(4_998L, restaurant.amountMinor)
    }

    @Test
    fun standaloneAmountAndPaymentMethodDoNotBecomeMerchant() {
        val entry = parse("支付成功￥5.99\n支付成功\n5.99\n交易方式\n花呗").single()

        assertEquals(FALLBACK_MERCHANT_TITLE, entry.merchantTitle)
        assertTrue(entry.merchantTitleFromFallback)
    }

    @Test
    fun paymentMethodsAndPromotionsBeforeMerchantAreSkipped() {
        listOf("花呗", "余额宝", "上海银行信用购", "招商银行储蓄卡(1234)").forEach { method ->
            val entry = parse(
                "支付成功\n￥48.40\n$method\n支付宝积分\n美团外卖专享优惠券\n立即领\n美团\n交易方式"
            ).single()
            assertEquals("美团", entry.merchantTitle)
            assertEquals(4_840L, entry.amountMinor)
        }
    }

    @Test
    fun invalidMerchantDoesNotPreventFirstCapture() {
        listOf("花呗", "上海银行信用购").forEach { method ->
            val entry = parse("支付成功\n￥48.40\n商户：$method\n交易方式").single()
            assertEquals(FALLBACK_MERCHANT_TITLE, entry.merchantTitle)
            assertTrue(entry.merchantTitleFromFallback)
        }
    }

    @Test
    fun merchantLabelInsidePromotionIsNotAField() {
        val entry = parse("支付成功\n￥48.40\n美团\n交易方式\n花呗\n商品优惠券").single()
        assertEquals("美团", entry.merchantTitle)
        assertEquals("花呗便利店", parse("支付成功\n￥1.00\n商户：花呗便利店").single().merchantTitle)
    }

    @Test
    fun rejectsDifferentAmountsWithoutAnExplicitResultHeading() {
        assertEquals(
            BillSyncFailureReason.AmountConflict,
            parser.parseWithDiagnostics("支付成功\n¥8.80\n¥9.90\n订单 1", FALLBACK_TIME).failureReason
        )
        assertEquals(880L, parse("支付成功\n¥8.80\n8.80元\n订单 1").single().amountMinor)
    }

    @Test
    fun historicalSuccessMessageDoesNotQualifyPaymentCodePage() {
        val page = "收付款\n95元\n扫一扫\n向商家付款\n条形码\n二维码\n" +
            "花呗 优先使用此付款方式 按钮\n" +
            "消息盒子 测试咖啡店 付款成功￥10.20 2小时前 点击查看全部消息"
        assertEquals(
            BillSyncFailureReason.CompletedStatusMissing,
            parser.parseWithDiagnostics(page, FALLBACK_TIME).failureReason
        )
        assertTrue(isNewPaymentFlow("确认付款\n$page"))
    }

    @Test
    fun successHeadingWinsOverInterleavedHomepageAmountsAndHistoricalIncome() {
        val entry = parse(
            "搜索\n95元\n支付成功￥9.00\n收付款\n回首页\n支付成功\n多云 31℃\n95元\n9.00\n" +
                "黄金会员\n扫一扫\n卡包\n向商家付款\n条形码\n测试生活超市\n￥9.00\n交易方式\n花呗\n" +
                "消息盒子 历史收款成功￥18.00 2小时前"
        ).single()
        assertEquals(900L, entry.amountMinor)
        assertEquals("测试生活超市", entry.merchantTitle)
        assertEquals("支出", entry.transactionKindLabel)
        assertTrue(!entry.merchantTitleFromFallback)
    }

    @Test
    fun rejectsConflictingSuccessHeadingsRatherThanTakingTheFirst() {
        assertEquals(
            BillSyncFailureReason.AmountConflict,
            parser.parseWithDiagnostics("支付成功￥9.00\n支付成功￥95.00\n交易方式\n花呗", FALLBACK_TIME).failureReason
        )
    }

    @Test
    fun combinedSuccessHeadingCanIdentifyMerchantWithoutDuplicateStatusNode() {
        val entry = parse("支付成功￥9.00\n9.00\n测试生活超市\n￥9.00\n交易方式\n花呗").single()
        assertEquals(900L, entry.amountMinor)
        assertEquals("测试生活超市", entry.merchantTitle)
    }

    @Test
    fun rejectsMissingOrAmbiguousRequiredEvidence() {
        listOf(
            "支付成功\n订单 1",
            "交易成功\n¥8.80\n订单 1",
            "支付成功\n¥8.80",
            "支付成功\n收款成功\n¥8.80\n订单 1"
        ).forEach { assertTrue(parse(it).isEmpty()) }
    }

    @Test
    fun rejectsInitiationPendingFailureAndCancellation() {
        listOf("确认付款", "待支付", "处理中", "支付失败", "已取消").forEach { status ->
            assertTrue(parse("$status\n支付成功\n¥8.80\n订单 1").isEmpty())
        }
    }

    @Test
    fun reportsStableReasonForEveryExistingRejectionBranch() {
        val cases = listOf(
            "" to BillSyncFailureReason.BlankText,
            "处理中\n支付成功\n¥8.80\n订单 1" to BillSyncFailureReason.RejectedStatus,
            "支出\n¥8.80\n订单 1" to BillSyncFailureReason.CompletedStatusMissing,
            "交易成功\n¥8.80\n订单 1" to BillSyncFailureReason.DirectionMissing,
            "支付成功\n收款成功\n¥8.80\n订单 1" to BillSyncFailureReason.DirectionConflict,
            "支付成功\n订单 1" to BillSyncFailureReason.AmountMissing,
            "支付成功\n¥8.80\n¥9.90\n订单 1" to BillSyncFailureReason.AmountConflict,
            "支付成功\n¥8.80" to BillSyncFailureReason.ContextMissing
        )

        cases.forEach { (pageText, expectedReason) ->
            assertEquals(
                expectedReason,
                parser.parseWithDiagnostics(pageText, FALLBACK_TIME).failureReason
            )
        }
    }

    private fun parse(text: String): List<ParsedBillEntry> =
        parser.parse(text, fallbackTransactionTimeText = FALLBACK_TIME)

    private companion object {
        const val FALLBACK_TIME = "2026-08-21 10:00"
    }
}

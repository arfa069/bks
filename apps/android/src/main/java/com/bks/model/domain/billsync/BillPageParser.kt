package com.bks.model.domain.billsync

import java.math.BigDecimal
import java.math.RoundingMode
import com.bks.model.domain.ledger.PaymentSource

data class ParsedBillEntry(
    val merchantTitle: String,
    val amountMinor: Long,
    val transactionKindLabel: String,
    val transactionTimeText: String,
    val parsedFields: List<String>,
    val merchantTitleFromFallback: Boolean
)

enum class BillSyncFailureReason(val code: String) {
    BlankText("blank_text"),
    RejectedStatus("rejected_status"),
    CompletedStatusMissing("completed_status_missing"),
    DirectionMissing("direction_missing"),
    DirectionConflict("direction_conflict"),
    AmountMissing("amount_missing"),
    AmountConflict("amount_conflict"),
    ContextMissing("context_missing"),
    TransactionTimeInvalid("transaction_time_invalid")
}

internal data class BillPageParseResult(
    val entries: List<ParsedBillEntry>,
    val failureReason: BillSyncFailureReason? = null
)

class BillPageParser {
    internal fun wechatOcrFailure(pageText: String): BillSyncFailureReason? = parseWithDiagnostics(
        pageText, "", PaymentSource.WECHAT, requireWechatContext = true
    ).failureReason
    fun parse(
        pageText: String,
        fallbackTransactionTimeText: String,
        paymentSource: PaymentSource = PaymentSource.OTHER
    ): List<ParsedBillEntry> = parseWithDiagnostics(pageText, fallbackTransactionTimeText, paymentSource).entries

    @Suppress("CyclomaticComplexMethod")
    internal fun parseWithDiagnostics(
        pageText: String,
        fallbackTransactionTimeText: String,
        paymentSource: PaymentSource = PaymentSource.OTHER,
        requireWechatContext: Boolean = false
    ): BillPageParseResult {
        val normalizedPage = pageText.normalizedLines().joinToString("\n")
        val lines = if (paymentSource == PaymentSource.WECHAT) {
            normalizedPage.replace(SPLIT_CURRENCY_REGEX, "$1$2").normalizedLines()
        } else {
            normalizedPage.normalizedLines()
        }
        val normalizedText = lines.joinToString("\n")
        if (normalizedText.isBlank()) {
            return BillPageParseResult(emptyList(), BillSyncFailureReason.BlankText)
        }
        if (REJECTED_STATUS.any(normalizedText::contains)) {
            return BillPageParseResult(emptyList(), BillSyncFailureReason.RejectedStatus)
        }
        val completedStatuses = lines.mapNotNull { it.completedStatus() }
        if (completedStatuses.isEmpty()) {
            return BillPageParseResult(emptyList(), BillSyncFailureReason.CompletedStatusMissing)
        }

        val directionEvidence = completedStatuses + lines.filter { line ->
            line in INFLOW_STATUS || line in OUTFLOW_STATUS || DIRECTIONAL_AMOUNT_REGEX.matches(line)
        }
        val hasInflow = directionEvidence.any { line -> INFLOW_STATUS.any(line::startsWith) }
        val hasOutflow = directionEvidence.any { line -> OUTFLOW_STATUS.any(line::startsWith) }
        if (!hasInflow && !hasOutflow) {
            return BillPageParseResult(emptyList(), BillSyncFailureReason.DirectionMissing)
        }
        if (hasInflow && hasOutflow) {
            return BillPageParseResult(emptyList(), BillSyncFailureReason.DirectionConflict)
        }
        val direction = if (hasInflow) PaymentDirection.Inflow else PaymentDirection.Outflow
        // The result heading states the paid amount, unlike background balances or pre-discount prices.
        val headingAmounts = lines.filter { it.completedStatus() != null }.flatMap(::currencyAmounts)
        val amounts = headingAmounts.ifEmpty { currencyAmounts(normalizedText) }.distinct()
        if (amounts.size != 1) {
            val reason = if (amounts.isEmpty()) BillSyncFailureReason.AmountMissing else BillSyncFailureReason.AmountConflict
            return BillPageParseResult(emptyList(), reason)
        }
        val amount = amounts.single()
        val merchant = extractMerchant(lines, amount)
        if ((requireWechatContext || CONTEXT_LABELS.none(normalizedText::contains)) &&
            !hasWechatResultContext(lines, amount, merchant, paymentSource)) {
            return BillPageParseResult(emptyList(), BillSyncFailureReason.ContextMissing)
        }

        val title = merchant ?: FALLBACK_MERCHANT_TITLE
        val kind = when {
            completedStatuses.any { it.startsWith("退款") } -> "退款"
            direction == PaymentDirection.Inflow -> "收入"
            else -> "支出"
        }
        val transactionTime = TRANSACTION_TIME_REGEX.find(normalizedText)?.value
            ?: lines.withIndex().firstNotNullOfOrNull { (index, line) ->
                TRANSACTION_TIME_LABELS.firstNotNullOfOrNull { label ->
                    line.takeIf { it.startsWith(label) }
                        ?.removePrefix(label)?.trimStart(' ', ':', '：')
                        ?.takeIf(String::isNotBlank)
                        ?: line.takeIf { it.trimEnd(':', '：') == label }
                            ?.let { lines.getOrNull(index + 1) }
                }
            }
            ?: fallbackTransactionTimeText
        return BillPageParseResult(
            entries = listOf(
                ParsedBillEntry(
                    merchantTitle = title,
                    amountMinor = amount,
                    transactionKindLabel = kind,
                    transactionTimeText = transactionTime,
                    parsedFields = listOf(
                        "商户=$title",
                        "金额=${amountMinorToText(amount)}",
                        "类型=$kind"
                    ),
                    merchantTitleFromFallback = merchant == null
                )
            )
        )
    }

    private fun hasWechatResultContext(
        lines: List<String>,
        amount: Long,
        merchant: String?,
        paymentSource: PaymentSource
    ): Boolean {
        if (paymentSource != PaymentSource.WECHAT || merchant == null || "返回商家" !in lines) return false
        val successIndex = lines.indexOf("支付成功")
        val returnIndex = lines.indexOf("返回商家")
        if (successIndex < 0 || returnIndex <= successIndex) return false
        return lines.subList(successIndex + 1, returnIndex).zipWithNext().any { (title, price) ->
            title.normalizeMerchantValue() == merchant && PLAIN_AMOUNT_REGEX.matches(price) &&
                currencyAmounts(price).singleOrNull() == amount
        }
    }

    private fun extractMerchant(lines: List<String>, amount: Long): String? {
        lines.forEachIndexed { index, line ->
            val inline = MERCHANT_LABELS.firstNotNullOfOrNull { label ->
                line.takeIf { it.startsWith("$label：") || it.startsWith("$label:") || it.startsWith("$label ") }
                    ?.removePrefix(label)
                    .orEmpty()
                    .trimStart(' ', ':', '：')
                    .normalizeMerchantValue()
                    .takeIf(::isMerchantValue)
            }
            if (inline != null) return inline
            if (line.trimEnd(' ', ':', '：') in MERCHANT_LABELS) {
                lines.getOrNull(index + 1)
                    ?.normalizeMerchantValue()
                    ?.takeIf(::isMerchantValue)
                    ?.let { return it }
            }
        }
        val detailTitleIndex = lines.indexOfFirst { it in BILL_DETAIL_TITLES }
        if (detailTitleIndex >= 0) {
            val header = lines.drop(detailTitleIndex + 1).takeWhile { line ->
                !PLAIN_AMOUNT_REGEX.matches(line) && !DIRECTIONAL_AMOUNT_REGEX.matches(line) &&
                    COMPLETED_STATUS.none(line::contains)
            }
            return header.map(String::normalizeMerchantValue).filter(::isStandaloneMerchantValue).singleOrNull()
        }
        val completedStatusIndex = lines.indexOfFirst { it.completedStatus() != null }
        if (completedStatusIndex == -1) return null
        val resultLines = lines
            .drop(completedStatusIndex + 1)
            .takeWhile { line -> !line.startsWithContextLabel() }
            .map(String::normalizeMerchantValue)
        // A mixed accessibility root can interleave homepage text with the result card.
        val adjacentMerchants = resultLines.zipWithNext().mapNotNull { (title, price) ->
            title.takeIf {
                isStandaloneMerchantValue(it) && PLAIN_AMOUNT_REGEX.matches(price) &&
                    currencyAmounts(price).singleOrNull() == amount
            }
        }.distinct()
        return adjacentMerchants.singleOrNull()
            ?: resultLines.filter(::isStandaloneMerchantValue).distinct().singleOrNull()
    }

    private fun isMerchantValue(value: String): Boolean =
        value.isNotBlank() &&
            value.any(Char::isLetter) &&
            value.length <= MAX_MERCHANT_LENGTH &&
            !PAYMENT_METHOD_REGEX.matches(value) &&
            MERCHANT_PROMOTION_TEXT.none(value::contains) &&
            value !in MERCHANT_NAVIGATION_LABELS &&
            value.trimEnd(' ', ':', '：') !in CONTEXT_LABELS &&
            !AMOUNT_REGEX.containsMatchIn(value) &&
            COMPLETED_STATUS.none(value::contains) &&
            REJECTED_STATUS.none(value::contains)

    private fun isStandaloneMerchantValue(value: String): Boolean =
        isMerchantValue(value) &&
            !PLAIN_AMOUNT_REGEX.matches(value) &&
            value !in MERCHANT_NAVIGATION_LABELS &&
            !value.startsWith("点击")
}

private enum class PaymentDirection { Inflow, Outflow }

internal fun parseAmountMinor(text: String): Long? = runCatching {
    BigDecimal(text.trim().replace(",", "").removePrefix("+"))
        .abs()
        .setScale(2, RoundingMode.HALF_UP)
        .movePointRight(2)
        .longValueExact()
        .takeIf { it > 0 }
}.getOrNull()

internal fun amountMinorToText(amountMinor: Long): String {
    val yuan = amountMinor / 100
    val cents = kotlin.math.abs(amountMinor % 100)
    return "$yuan.${cents.toString().padStart(2, '0')}"
}

internal fun String.normalizedLines(): List<String> = lineSequence()
    .map { it.trim() }
    .filter(String::isNotBlank)
    .toList()

// A failed/partial read is not evidence that a completed payment has ended.
internal fun isNewPaymentFlow(pageText: String): Boolean {
    val lines = pageText.normalizedLines()
    return lines.none { it.completedStatus() != null } &&
        lines.any { it in PAYMENT_INITIATION_LABELS }
}

// Historical message summaries containing a success phrase are not current transaction status.
private fun String.completedStatus(): String? = COMPLETED_STATUS.firstOrNull { status ->
    this == status || (startsWith(status) && AMOUNT_REGEX.matches(removePrefix(status).trim()))
}

private fun currencyAmounts(text: String): List<Long> = AMOUNT_REGEX.findAll(text)
    .mapNotNull { match -> match.groupValues.drop(1).firstOrNull(String::isNotBlank) }
    .mapNotNull(::parseAmountMinor)
    .toList()

private fun String.normalizeMerchantValue(): String =
    trim().replace(MERCHANT_WHITESPACE_REGEX, " ")

private fun String.startsWithContextLabel(): Boolean =
    CONTEXT_LABELS.any { label -> startsWith(label) }

internal const val FALLBACK_MERCHANT_TITLE = "其他应用支付"

private const val MAX_MERCHANT_LENGTH = 80
private val AMOUNT_REGEX = Regex(
    "(?:[¥￥]\\s*([0-9]{1,9}(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)|" +
        "([0-9]{1,9}(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)\\s*元)"
)
private val PLAIN_AMOUNT_REGEX = Regex(
    "^[+-]?(?:[¥￥]\\s*)?[0-9]{1,9}(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?(?:\\s*元)?$"
)
private val SPLIT_CURRENCY_REGEX = Regex("(?m)^([¥￥])\\n([0-9]{1,9}(?:\\.[0-9]{1,2})?)$")
private val MERCHANT_WHITESPACE_REGEX = Regex("[\\s\\u3000]+")
private val TRANSACTION_TIME_REGEX = Regex(
    "\\d{4}[-/.年]\\d{1,2}[-/.月]\\d{1,2}(?:日)?\\s+\\d{1,2}:\\d{2}(?::\\d{2})?"
)
private val TRANSACTION_TIME_LABELS = listOf("交易时间", "创建时间", "支付时间", "付款时间")
private val COMPLETED_STATUS = listOf(
    "支付成功", "付款成功", "交易成功", "收款成功", "收款到账", "已收款",
    "已支付", "扣款成功", "退款成功", "退款到账", "交易完成", "已完成"
)
private val INFLOW_STATUS = listOf("收款成功", "收款到账", "已收款", "收入", "入账", "退款成功", "退款到账")
private val OUTFLOW_STATUS = listOf("支付成功", "付款成功", "已支付", "扣款成功", "支出")
private val REJECTED_STATUS = listOf(
    "待支付", "待付款", "处理中", "支付失败", "付款失败", "交易失败", "已取消", "交易取消",
    "输入密码", "支付密码", "确认付款", "立即支付", "立即付款", "继续支付"
)
private val CONTEXT_LABELS = listOf(
    "商户", "收款方", "付款方", "交易对象", "对方", "商品", "订单", "交易单号", "付款方式",
    "支付方式", "交易时间", "创建时间", "账单", "交易方式"
)
private val MERCHANT_LABELS = listOf("商户名称", "商户", "收款方", "付款方", "交易对象", "对方", "商品")
private val MERCHANT_NAVIGATION_LABELS = setOf("回首页", "完成", "返回", "返回商家", "全部账单", "账单详情", "交易详情", "账单明细", "支付凭证")
private val BILL_DETAIL_TITLES = setOf("账单详情", "交易详情", "账单明细", "支付凭证")
private val DIRECTIONAL_AMOUNT_REGEX = Regex("(?:支出|收入)\\s*[0-9]+(?:\\.[0-9]{1,2})?\\s*元")
private val PAYMENT_METHOD_REGEX = Regex(
    "^(?:花呗(?:分期)?|余额宝|余额|支付宝余额|银行卡|信用卡|储蓄卡|借记卡|信用购|" +
        ".{1,24}银行(?:信用购|信用卡|储蓄卡|借记卡|贷记卡))(?:\\s*[（(][^()（）]{1,24}[）)])?$"
)
private val MERCHANT_PROMOTION_TEXT = listOf("优惠券", "支付宝积分", "立即领", "免费领", "可兑换", "支付遇财神", "摇一摇")
private val PAYMENT_INITIATION_LABELS = setOf(
    "确认付款", "立即付款", "立即支付", "继续支付", "待支付", "待付款",
    "输入支付密码", "请输入支付密码", "请输入付款密码"
)

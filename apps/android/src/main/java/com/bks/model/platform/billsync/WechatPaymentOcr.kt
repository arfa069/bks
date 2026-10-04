package com.bks.model.platform.billsync

import com.bks.model.domain.billsync.BillPageParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

internal data class WechatOcrResult(
    val text: String? = null,
    val reason: String? = null,
    val failureDetail: String? = null
)

/** One bounded OCR wave per verified page; never retains images or recognized text. */
internal class WechatPaymentOcr {
    private val mutex = Mutex()
    private var attemptedToken: Long? = null

    suspend fun read(
        token: Long,
        windowId: Int,
        stillCurrent: () -> Boolean,
        recognize: suspend (Int, () -> Boolean) -> String?
    ): WechatOcrResult {
        if (!mutex.tryLock()) return WechatOcrResult(reason = "wechat_ocr_in_flight")
        try {
            if (!stillCurrent()) return WechatOcrResult(reason = "wechat_ocr_stale")
            if (attemptedToken == token) return WechatOcrResult(reason = "wechat_ocr_attempts_exhausted")
            attemptedToken = token
            var failureDetail: String? = null
            repeat(3) { attempt ->
                if (attempt > 0) delay(750L)
                if (!stillCurrent()) return WechatOcrResult(reason = "wechat_ocr_stale")
                val text = try {
                    withTimeoutOrNull(6_000L) { recognize(windowId, stillCurrent) }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                if (!stillCurrent()) return WechatOcrResult(reason = "wechat_ocr_stale")
                val normalized = text?.let(::normalizeResult)
                failureDetail = failureDetail(normalized)
                if (failureDetail == null) return WechatOcrResult(text = normalized)
            }
            return WechatOcrResult(reason = "wechat_ocr_no_result", failureDetail = failureDetail)
        } finally {
            mutex.unlock()
        }
    }

    private fun failureDetail(text: String?): String? = when {
        text == null -> "screenshot_or_recognizer_unavailable"
        text.length > MAX_CAPTURE_CHARACTERS -> "text_limit"
        else -> BillPageParser().wechatOcrFailure(text)?.code
    }

    private fun normalizeResult(text: String): String {
        val lines = text.lines().map { line ->
            // Bundled Chinese ML Kit reads the circular success icon as "0" or "。".
            if (SUCCESS_ICON_HEADING.matches(line.trim())) "支付成功" else line.trim()
        }.toMutableList()
        val start = lines.indexOf("支付成功")
        val end = lines.indexOf("返回商家")
        if (start < 0 || end <= start) return lines.joinToString("\n")
        val body = lines.subList(start + 1, end)
        val amounts = body.withIndex().filter { DECIMAL_AMOUNT.matches(it.value) }
        // The same recognizer can omit the standalone currency glyph. Only repair one
        // exact decimal in the complete dedicated result layout, never arbitrary numbers
        // or foreign currency. The strict parser still validates its adjacent merchant.
        if (amounts.size == 1 && body.none { line -> line.any { it.category == CharCategory.CURRENCY_SYMBOL } }) {
            val index = start + 1 + amounts.single().index
            lines[index] = "￥${lines[index]}"
        }
        return lines.joinToString("\n")
    }

    private companion object {
        val SUCCESS_ICON_HEADING = Regex("[0。]\\s*支付成功")
        val DECIMAL_AMOUNT = Regex("[0-9]{1,9}\\.[0-9]{2}")
    }
}

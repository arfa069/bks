package com.bks.view.billsync

import com.bks.model.domain.diagnostics.BILL_REVIEW_OVERLAY_EVENT
import com.bks.model.domain.diagnostics.DiagnosticComponent
import com.bks.model.domain.diagnostics.DiagnosticEvent
import com.bks.model.domain.diagnostics.DiagnosticEventMetadata
import com.bks.model.domain.diagnostics.DiagnosticLevel
import com.bks.model.domain.diagnostics.DiagnosticRecorder
import com.bks.model.domain.diagnostics.DiagnosticSource
import com.bks.model.domain.ledger.PendingEntry
import java.security.MessageDigest

/** A stable opaque correlation key; no candidate fields or exception messages are logged. */
internal fun overlayCorrelationId(stableId: String): String = MessageDigest.getInstance("SHA-256")
    .digest(stableId.toByteArray(Charsets.UTF_8)).take(12).joinToString("") { "%02x".format(it) }

@Suppress("LongParameterList")
internal fun DiagnosticRecorder.recordOverlayEvent(
    entry: PendingEntry,
    correlationId: String,
    action: String,
    durationMillis: Long,
    reason: String? = null,
    failure: Throwable? = null
) {
    runCatching {
        record(DiagnosticEvent(metadata = DiagnosticEventMetadata(
            level = if (failure == null) DiagnosticLevel.Info else DiagnosticLevel.Warning,
            component = DiagnosticComponent.AutomaticBookkeeping,
            event = BILL_REVIEW_OVERLAY_EVENT,
            traceId = correlationId,
            source = DiagnosticSource.Accessibility,
            outcome = action,
            reason = reason,
            durationMillis = durationMillis.coerceAtLeast(0),
            attributes = buildMap {
                put("stage", "overlay")
                put("eventName", action)
                put("requestId", correlationId)
                put("paymentSource", entry.source.name)
                failure?.let { put("errorClass", it.javaClass.simpleName) }
            }
        )))
    }
}

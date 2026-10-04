package com.bks.view.billsync

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.bks.model.domain.diagnostics.DiagnosticRecorder
import com.bks.model.domain.diagnostics.NoOpDiagnosticRecorder
import com.bks.model.domain.ledger.CaptureReason
import com.bks.model.domain.ledger.PaymentSource
import com.bks.model.domain.ledger.PendingEntry
import com.bks.model.domain.ledger.LedgerRepository
import com.bks.model.domain.review.ReviewQueueRepository
import com.bks.model.domain.settings.UserPreferences
import com.bks.model.platform.billsync.BillReviewOverlayHost
import com.bks.model.platform.billsync.BillSyncAccessibilityService
import com.bks.viewmodel.billsync.BillReviewDraft
import com.bks.viewmodel.billsync.BillReviewOverlayViewModel
import com.bks.viewmodel.billsync.BillReviewSubmitResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** A focusable accessibility window so editing stays above the payment app. */
@Suppress("TooManyFunctions", "LongParameterList")
internal class AndroidBillReviewOverlayHost(
    private val service: BillSyncAccessibilityService,
    reviewQueueRepository: ReviewQueueRepository,
    ledgerRepository: LedgerRepository,
    private val enabled: Flow<UserPreferences>,
    private val overlayEnabled: StateFlow<Boolean>,
    private val diagnosticRecorder: DiagnosticRecorder = NoOpDiagnosticRecorder,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val readForeground: () -> BillReviewForeground = BillReviewForegroundReader(service)::read,
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
    private val isLocked: () -> Boolean = {
        service.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    },
    private val addWindow: (View, WindowManager.LayoutParams) -> Unit = { view, params ->
        service.getSystemService(WindowManager::class.java).addView(view, params)
    },
    private val removeWindow: (View) -> Unit = {
        service.getSystemService(WindowManager::class.java).removeViewImmediate(it)
    }
) : BillReviewOverlayHost {
    private val viewModel = BillReviewOverlayViewModel(reviewQueueRepository, ledgerRepository)
    private val queue = ArrayDeque<OverlayRequest>()
    private val seen = mutableSetOf<String>()
    private var current: OverlayRequest? = null
    private var currentView: View? = null
    private var automaticEnabled = (enabled as? StateFlow<UserPreferences>)?.value?.automaticBookkeepingEnabled
    private var promptEnabled = overlayEnabled.value
    private var closed = false
    private var submitting = false
    private var dismissing = false
    private val motion = BillReviewOverlayMotion()
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) dismissAll("screen_off")
        }
    }

    init {
        runCatching { service.registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF)) }
        scope.launch { enabled.collect { value ->
            automaticEnabled = value.automaticBookkeepingEnabled
            if (!value.automaticBookkeepingEnabled) dismissAll("automatic_disabled") else reconcile()
        } }
        scope.launch { overlayEnabled.collect { value ->
            promptEnabled = value
            if (!value) dismissAll("prompt_disabled")
        } }
    }

    override fun offer(entries: List<PendingEntry>) {
        scope.launch {
            entries.filter { seen.add(it.id) }.forEach { entry ->
                val request = OverlayRequest(entry, uptimeMillis())
                record(request, "requested")
                val reason = when {
                    entry.captureReason != CaptureReason.ACCESSIBILITY_AUTO -> "not_automatic_capture"
                    entry.source.paymentPackage() == null -> "unsupported_source"
                    else -> disabledReason()
                }
                if (reason == null) queue.addLast(request) else record(request, "skipped", reason)
            }
            reconcile()
        }
    }

    override fun onWindowChanged(packageName: String?, ownActivity: Boolean) {
        scope.launch {
            // Event package/class can describe IME, System UI or our own overlay, or arrive late.
            // Avoid querying windows on the idle path.
            if (current != null || queue.isNotEmpty()) reconcile()
        }
    }

    override fun close() {
        closed = true
        dismissAll("service_closed")
        runCatching { service.unregisterReceiver(screenOffReceiver) }
        scope.cancel()
    }

    private fun dismissAll(reason: String) {
        queue.forEach { record(it, "skipped", reason) }
        queue.clear()
        removeCurrent(reason)
    }

    private fun removeCurrent(reason: String) {
        current?.let { request ->
            record(request, if (currentView == null) "skipped" else "closed", reason)
            request.loadJob?.cancel()
            request.waitJob?.cancel()
        }
        current = null
        currentView?.let {
            motion.cancel(it)
            runCatching { removeWindow(it) }
        }
        currentView = null
        submitting = false
        dismissing = false
    }

    private fun disabledReason(): String? = when {
        closed -> "service_closed"
        automaticSetting() == false -> "automatic_disabled"
        !promptEnabled || !overlayEnabled.value -> "prompt_disabled"
        isLocked() -> "device_locked"
        else -> null
    }

    private fun automaticSetting(): Boolean? =
        (enabled as? StateFlow<UserPreferences>)?.value?.automaticBookkeepingEnabled ?: automaticEnabled

    private fun reconcile() {
        if (current == null) current = queue.removeFirstOrNull()
        val request = current ?: return
        val reason = disabledReason()
        if (reason != null) {
            dismissAll(reason)
            return
        }
        if (automaticSetting() == null) {
            waitForForeground(request, "settings_unavailable")
            return
        }
        when (val foreground = readForeground()) {
            is BillReviewForeground.Unknown -> waitForForeground(request, foreground.reason)
            is BillReviewForeground.Application -> {
                if (foreground.packageName != request.entry.source.paymentPackage()) {
                    dismissAll("payment_app_left")
                    return
                }
                request.waitJob?.cancel()
                request.waitJob = null
                request.waitStartedAt = null
                if (currentView == null && request.loadJob == null) loadAndShow(request)
            }
        }
    }

    private fun waitForForeground(request: OverlayRequest, reason: String) {
        val started = request.waitStartedAt ?: uptimeMillis().also {
            request.waitStartedAt = it
            record(request, "waiting", reason)
        }
        if (uptimeMillis() - started >= FOREGROUND_WAIT_MILLIS) {
            dismissAll("foreground_timeout")
            return
        }
        if (request.waitJob != null) return
        request.waitJob = scope.launch {
            delay(FOREGROUND_RETRY_MILLIS)
            if (current !== request) return@launch
            request.waitJob = null
            reconcile()
        }
    }

    private fun loadAndShow(request: OverlayRequest) {
        request.loadJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val draft = request.draft ?: viewModel.load(request.entry)
                if (current !== request) return@launch
                if (draft == null) {
                    removeCurrent("candidate_unavailable")
                    reconcile()
                    return@launch
                }
                request.draft = draft
                if (!viewModel.isPending(request.entry.id)) {
                    if (current !== request) return@launch
                    removeCurrent("candidate_stale")
                    reconcile()
                    return@launch
                }
                if (current === request && canAttach(request)) show(request, draft)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (current !== request) return@launch
                record(request, "failed", "load_failed", failure)
                removeCurrent("load_failed")
                reconcile()
            } finally {
                request.loadJob = null
            }
        }
        request.loadJob?.start()
    }

    private fun canAttach(request: OverlayRequest): Boolean {
        val reason = disabledReason()
        if (reason != null) {
            dismissAll(reason)
            return false
        }
        return when (val foreground = readForeground()) {
            is BillReviewForeground.Unknown -> {
                waitForForeground(request, foreground.reason)
                false
            }
            is BillReviewForeground.Application -> {
                if (foreground.packageName == request.entry.source.paymentPackage()) true else {
                    dismissAll("payment_app_left")
                    false
                }
            }
        }
    }

    private fun show(request: OverlayRequest, draft: BillReviewDraft) {
        val panel = BillReviewOverlayPanel.create(service, draft)
        bindActions(draft, panel.controls)
        attachWindow(request, panel.root)
    }

    private fun bindActions(draft: BillReviewDraft, controls: OverlayControls) {
        val title = controls.title
        val amount = controls.amount
        val category = controls.category
        val note = controls.note
        val error = controls.error
        val later = controls.later
        val confirm = controls.confirm
        later.setOnClickListener { finishCurrent("user_deferred") }
        controls.close.setOnClickListener { finishCurrent("user_closed") }
        confirm.setOnClickListener {
            if (submitting || dismissing) return@setOnClickListener
            submitting = true
            confirm.isEnabled = false
            later.isEnabled = false
            controls.close.isEnabled = false
            error.visibility = View.VISIBLE
            error.text = "正在录入…"
            scope.launch {
                val result = viewModel.confirm(
                    draft, amount.text.toString(), title.text.toString(),
                    draft.categories.getOrNull(category.selectedItemPosition - 1)?.id,
                    note.text.toString()
                )
                if (current?.entry?.id != draft.entry.id || dismissing) return@launch
                when (result) {
                    BillReviewSubmitResult.Confirmed -> {
                        Toast.makeText(service, "已确认入账", Toast.LENGTH_SHORT).show()
                        finishCurrent("confirmed")
                        return@launch
                    }
                    BillReviewSubmitResult.Stale -> {
                        Toast.makeText(service, "该账目已被处理", Toast.LENGTH_SHORT).show()
                        finishCurrent("candidate_stale")
                        return@launch
                    }
                    is BillReviewSubmitResult.Invalid -> error.text = result.message
                    BillReviewSubmitResult.Failed -> error.text = "录入失败，请重试"
                }
                submitting = false
                confirm.isEnabled = true
                later.isEnabled = true
                controls.close.isEnabled = true
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun attachWindow(request: OverlayRequest, content: View) {
        val context = service
        val scroll = BillReviewOverlayScrollView(context, { finishCurrent() }).apply {
            addView(content)
            isFocusableInTouchMode = true
            setOnApplyWindowInsetsListener { view, insets ->
                view.setPadding(0, 0, 0, insets.systemWindowInsetBottom)
                insets
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            dimAmount = 0.32f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            windowAnimations = 0
        }
        // Final synchronous check immediately before crossing the WindowManager boundary.
        if (current !== request || !canAttach(request)) return
        val attached = runCatching { addWindow(scroll, params) }
        if (attached.isSuccess) {
            currentView = scroll
            record(request, "shown")
            scroll.requestFocus()
            motion.enter(scroll)
        } else {
            record(request, "failed", "add_view_failed", attached.exceptionOrNull())
            removeCurrent("add_view_failed")
            reconcile()
        }
    }

    private fun finishCurrent(reason: String = "user_dismissed") {
        if (dismissing) return
        val view = currentView
        if (view == null) {
            removeCurrent(reason)
            reconcile()
            return
        }
        dismissing = true
        (view as? BillReviewOverlayScrollView)?.interactionBlocked = true
        motion.exit(view) {
            if (currentView !== view) return@exit
            removeCurrent(reason)
            reconcile()
        }
    }

    private fun record(request: OverlayRequest, action: String, reason: String? = null, failure: Throwable? = null) {
        diagnosticRecorder.recordOverlayEvent(
            request.entry, request.correlationId, action,
            uptimeMillis() - request.offeredAt, reason, failure
        )
    }

    private class OverlayRequest(val entry: PendingEntry, val offeredAt: Long) {
        val correlationId = overlayCorrelationId(entry.id)
        var draft: BillReviewDraft? = null
        var loadJob: Job? = null
        var waitJob: Job? = null
        var waitStartedAt: Long? = null
    }

    private companion object {
        const val FOREGROUND_WAIT_MILLIS = 2_000L
        const val FOREGROUND_RETRY_MILLIS = 100L
    }
}

internal fun PaymentSource.displayName(): String = when (this) {
    PaymentSource.ALIPAY -> "支付宝"
    PaymentSource.WECHAT -> "微信"
    else -> "支付应用"
}

private fun PaymentSource.paymentPackage(): String? = when (this) {
    PaymentSource.ALIPAY -> "com.eg.android.AlipayGphone"
    PaymentSource.WECHAT -> "com.tencent.mm"
    else -> null
}

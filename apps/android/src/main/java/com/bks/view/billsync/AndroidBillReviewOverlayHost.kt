package com.bks.view.billsync

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** A focusable accessibility window so editing stays above the payment app. */
@Suppress("TooManyFunctions")
class AndroidBillReviewOverlayHost(
    private val service: BillSyncAccessibilityService,
    reviewQueueRepository: ReviewQueueRepository,
    ledgerRepository: LedgerRepository,
    enabled: Flow<UserPreferences>,
    overlayEnabled: StateFlow<Boolean>
) : BillReviewOverlayHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val viewModel = BillReviewOverlayViewModel(reviewQueueRepository, ledgerRepository)
    private val windows = service.getSystemService(WindowManager::class.java)
    private val keyguard = service.getSystemService(KeyguardManager::class.java)
    private val queue = ArrayDeque<PendingEntry>()
    private val seen = mutableSetOf<String>()
    private var current: PendingEntry? = null
    private var currentView: View? = null
    private var activePaymentPackage: String? = null
    private var automaticEnabled = false
    private var promptEnabled = overlayEnabled.value
    private var closed = false
    private var submitting = false
    private var dismissing = false
    private val motion = BillReviewOverlayMotion()
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) dismissAll()
        }
    }

    init {
        runCatching { service.registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF)) }
        scope.launch { enabled.collect { value ->
            automaticEnabled = value.automaticBookkeepingEnabled
            if (!automaticEnabled) dismissAll()
        } }
        scope.launch { overlayEnabled.collect { value ->
            promptEnabled = value
            if (!value) dismissAll()
        } }
    }

    override fun offer(entries: List<PendingEntry>) {
        scope.launch {
            if (closed) return@launch
            if (!automaticEnabled || !promptEnabled || keyguard.isKeyguardLocked) return@launch
            entries.filter { seen.add(it.id) }.forEach(queue::addLast)
            showNext()
        }
    }

    override fun onWindowChanged(packageName: String?, ownActivity: Boolean) {
        scope.launch {
            if (ownActivity) {
                activePaymentPackage = null
                dismissAll()
                return@launch
            }
            if (closed || packageName == null) return@launch
            if (packageName == service.packageName || packageName == keyboardPackage()) return@launch
            if (packageName in PAYMENT_PACKAGES) {
                if (activePaymentPackage != null && activePaymentPackage != packageName) dismissAll()
                activePaymentPackage = packageName
            } else {
                activePaymentPackage = null
                dismissAll()
            }
        }
    }

    override fun close() {
        closed = true
        dismissAll()
        runCatching { service.unregisterReceiver(screenOffReceiver) }
        scope.cancel()
    }

    private fun dismissAll() {
        queue.clear()
        removeCurrent()
    }

    private fun removeCurrent() {
        currentView?.let {
            motion.cancel(it)
            runCatching { windows.removeViewImmediate(it) }
        }
        currentView = null
        current = null
        submitting = false
        dismissing = false
    }

    private fun showNext() {
        if (current != null || closed) return
        if (!automaticEnabled || !promptEnabled || keyguard.isKeyguardLocked) return
        val candidate = queue.removeFirstOrNull() ?: return
        if (candidate.source.paymentPackage() != activePaymentPackage) {
            showNext()
            return
        }
        current = candidate
        scope.launch {
            val draft = runCatching { viewModel.load(candidate) }.getOrNull()
            if (current?.id != candidate.id) return@launch
            if (draft == null) {
                removeCurrent()
                showNext()
            } else {
                show(draft)
            }
        }
    }

    private fun show(draft: BillReviewDraft) {
        val panel = BillReviewOverlayPanel.create(service, draft)
        bindActions(draft, panel.controls)
        attachWindow(panel.root)
    }

    private fun bindActions(draft: BillReviewDraft, controls: OverlayControls) {
        val title = controls.title
        val amount = controls.amount
        val category = controls.category
        val note = controls.note
        val error = controls.error
        val later = controls.later
        val confirm = controls.confirm
        later.setOnClickListener { finishCurrent() }
        controls.close.setOnClickListener { finishCurrent() }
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
                if (current?.id != draft.entry.id || dismissing) return@launch
                when (result) {
                    BillReviewSubmitResult.Confirmed -> {
                        Toast.makeText(service, "已确认入账", Toast.LENGTH_SHORT).show()
                        finishCurrent()
                        return@launch
                    }
                    BillReviewSubmitResult.Stale -> {
                        Toast.makeText(service, "该账目已被处理", Toast.LENGTH_SHORT).show()
                        finishCurrent()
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
    private fun attachWindow(content: View) {
        val context = service
        val scroll = BillReviewOverlayScrollView(context, ::finishCurrent).apply {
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
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            windowAnimations = 0
        }
        if (runCatching { windows.addView(scroll, params) }.isSuccess) {
            currentView = scroll
            scroll.requestFocus()
            motion.enter(scroll)
        } else {
            finishCurrent()
        }
    }

    private fun finishCurrent() {
        if (dismissing) return
        val view = currentView
        if (view == null) {
            removeCurrent()
            showNext()
            return
        }
        dismissing = true
        (view as? BillReviewOverlayScrollView)?.interactionBlocked = true
        motion.exit(view) {
            if (currentView !== view) return@exit
            removeCurrent()
            showNext()
        }
    }

    private fun keyboardPackage(): String? = Settings.Secure.getString(
        service.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD
    )?.substringBefore('/')

    private companion object {
        val PAYMENT_PACKAGES = setOf("com.eg.android.AlipayGphone", "com.tencent.mm")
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

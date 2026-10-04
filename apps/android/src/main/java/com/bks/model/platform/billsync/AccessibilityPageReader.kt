package com.bks.model.platform.billsync

import android.os.Build
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.ven.assists.AssistsCore

internal class AccessibilityPageReader(
    private val rootsProvider: (AssistsCore.NodeLookupScope) -> List<AccessibilityNodeInfo>,
    private val uptimeClock: () -> Long,
    private val readablePageCollector: (AccessibilityNodeInfo) -> ReadablePageCapture =
        AccessibilityNodeInfo::collectReadablePageCapture
) {
    private val wechatWindowGate = WechatPaymentWindowGate()

    fun observeWindow(event: AccessibilityEvent) {
        val activeWechatWindow = if (wechatWindowGate.hasVerifiedWindow() &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.packageName?.toString() != WECHAT_PACKAGE_NAME) {
            rootsProvider(AssistsCore.NodeLookupScope.ActiveWindow).singleOrNull()
                ?.takeIf { it.packageName?.toString() == WECHAT_PACKAGE_NAME }?.windowId
        } else null
        wechatWindowGate.observe(event, activeWechatWindow)
    }

    fun resetWindow() = wechatWindowGate.reset()

    fun ocrToken(root: AccessibilityNodeInfo): Long? =
        if (root.packageName?.toString() == WECHAT_PACKAGE_NAME && !root.hasSensitiveBackfillInput()) {
            wechatWindowGate.ocrToken(root.windowId)
        } else null

    fun lookup(
        trigger: CaptureTrigger,
        eventSnapshot: AccessibilityEvent?
    ): TimedCaptureRootLookup {
        val startedAt = uptimeClock()
        val eventRoot = runCatching { eventSnapshot?.source }.getOrNull()
        val selection = selectCaptureRoot(eventRoot, trigger.windowId) {
            rootsProvider(AssistsCore.NodeLookupScope.ActiveWindow)
        }
        BillSyncCaptureLog.roots(
            emptyList(),
            selection.activeRoots,
            selection.root,
            trigger.packageName,
            trigger.windowId
        )
        return TimedCaptureRootLookup(
            selection = selection,
            durationMillis = (uptimeClock() - startedAt).coerceAtLeast(0L)
        )
    }

    fun read(root: AccessibilityNodeInfo): ReadablePageCapture {
        if (root.packageName?.toString() != WECHAT_PACKAGE_NAME) return readablePageCollector(root)
        val attributes = wechatWindowGate.diagnosticAttributes()
        return if (!wechatWindowGate.allows(root.windowId)) {
            ReadablePageCapture(
                "", 0, false,
                failureReason = "wechat_window_unverified",
                diagnosticAttributes = attributes
            )
        } else {
            readablePageCollector(root).copy(diagnosticAttributes = attributes)
        }
    }
}

internal data class TimedCaptureRootLookup(
    val selection: CaptureRootSelection,
    val durationMillis: Long
)

internal data class CaptureRootSelection(
    val activeRoots: List<AccessibilityNodeInfo>,
    val root: AccessibilityNodeInfo?,
    val source: CaptureRootSource
)

internal enum class CaptureRootSource(val logValue: String) {
    Event("event"),
    Active("active"),
    None("none")
}

internal fun selectCaptureRoot(
    eventRoot: AccessibilityNodeInfo?,
    eventWindowId: Int,
    activeRootsProvider: () -> List<AccessibilityNodeInfo>
): CaptureRootSelection {
    val matchingEventRoot = eventRoot?.takeIf { root ->
        // WeChat events may originate from a receipt-shaped chat bubble. Always inspect its active window.
        root.packageName?.toString() == ALIPAY_PACKAGE_NAME &&
            (eventWindowId < 0 || root.windowId == eventWindowId)
    }
    val activeRoots = if (matchingEventRoot == null) activeRootsProvider() else emptyList()
    val paymentActiveRoots = activeRoots.filter { root ->
        root.packageName?.toString() in PAYMENT_PACKAGE_NAMES
    }
    val activeRoot = paymentActiveRoots.firstOrNull { root ->
        eventWindowId >= 0 && root.windowId == eventWindowId
    } ?: paymentActiveRoots.firstOrNull()
    return CaptureRootSelection(
        activeRoots = activeRoots,
        root = matchingEventRoot ?: activeRoot,
        source = when {
            matchingEventRoot != null -> CaptureRootSource.Event
            activeRoot != null -> CaptureRootSource.Active
            else -> CaptureRootSource.None
        }
    )
}

internal data class ReadablePageCapture(
    val pageText: String,
    val visitedNodeCount: Int,
    val nodeLimitReached: Boolean,
    val failureReason: String? = null,
    val diagnosticAttributes: Map<String, String> = emptyMap()
)

internal fun AccessibilityNodeInfo.collectReadableText(): String = collectReadablePageCapture().pageText

@Suppress("CyclomaticComplexMethod")
internal fun AccessibilityNodeInfo.collectReadablePageCapture(): ReadablePageCapture {
    val lines = linkedMapOf<String, Rect>()
    var visitedNodes = 0
    var collectedCharacters = 0
    var nodeLimitReached = false

    fun add(value: CharSequence?, bounds: Rect) {
        val line = value?.toString()?.trim()?.takeIf(String::isNotBlank) ?: return
        if (line in lines) return
        val addedCharacters = line.length + if (lines.isEmpty()) 0 else 1
        if (collectedCharacters + addedCharacters > MAX_CAPTURE_CHARACTERS) return
        lines[line] = bounds
        collectedCharacters += addedCharacters
    }

    val pendingNodes = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
    pendingNodes.add(this to 0)
    while (pendingNodes.isNotEmpty() && visitedNodes < MAX_CAPTURE_NODES) {
        val (node, depth) = pendingNodes.removeFirst()
        visitedNodes += 1
        if (node.isPassword || node.isEditable) continue
        if (node.isVisibleToUser) {
            val bounds = Rect().also(node::getBoundsInScreen)
            add(node.text, bounds)
            add(node.contentDescription, bounds)
            add(node.hintText, bounds)
            add(node.paneTitle, bounds)
            add(node.tooltipText, bounds)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(node.stateDescription, bounds)
        }
        if (depth == MAX_CAPTURE_DEPTH || collectedCharacters >= MAX_CAPTURE_CHARACTERS) continue
        for (index in 0 until node.childCount) {
            if (visitedNodes + pendingNodes.size >= MAX_CAPTURE_NODES) {
                nodeLimitReached = true
                break
            }
            node.getChild(index)?.let { pendingNodes.add(it to depth + 1) }
        }
    }

    return ReadablePageCapture(
        // Traverse breadth first to keep the node budget, then restore visual reading order.
        pageText = lines.entries.sortedWith(compareBy({ it.value.top }, { it.value.left }))
            .joinToString("\n") { it.key },
        visitedNodeCount = visitedNodes,
        nodeLimitReached = nodeLimitReached || pendingNodes.isNotEmpty()
    )
}

internal const val MAX_CAPTURE_NODES = 512
internal const val MAX_CAPTURE_DEPTH = 24
internal const val MAX_CAPTURE_CHARACTERS = 16 * 1024

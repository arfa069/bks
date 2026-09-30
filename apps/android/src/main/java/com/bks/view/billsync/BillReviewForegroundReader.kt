package com.bks.view.billsync

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo

internal sealed interface BillReviewForeground {
    data class Application(val packageName: String) : BillReviewForeground
    data class Unknown(val reason: String) : BillReviewForeground
}

/** Window events only wake the host; the current application window decides eligibility. */
internal class BillReviewForegroundReader(
    private val ownPackage: String,
    private val readWindows: () -> List<AccessibilityWindowInfo>
) {
    constructor(service: AccessibilityService) : this(service.packageName, { service.windows })

    @Suppress("DEPRECATION")
    fun read(): BillReviewForeground = runCatching {
        val windows = readWindows().sortedByDescending { it.layer }
        try {
            selectApplication(windows)
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) windows.forEach { it.recycle() }
        }
    }.getOrElse { BillReviewForeground.Unknown("window_query_failed") }

    @Suppress("DEPRECATION")
    private fun selectApplication(windows: List<AccessibilityWindowInfo>): BillReviewForeground {
        val packages = mutableMapOf<Int, String?>()
        val packageOf: (AccessibilityWindowInfo) -> String? = { packageOf(it, packages) }

        var application: AccessibilityWindowInfo? = null
        for (window in windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }) {
            when (overlayParent(window, windows, packageOf)) {
                OverlayParent.Own -> continue
                OverlayParent.Unknown -> return BillReviewForeground.Unknown("overlay_parent_unavailable")
                OverlayParent.Other -> {
                    application = window
                    break
                }
            }
        }
        application ?: return BillReviewForeground.Unknown("application_window_unavailable")

        val obstructed = windows.takeWhile { it.layer >= application.layer }.any { isObstructing(it, packageOf) }
        if (obstructed) return BillReviewForeground.Unknown("system_window")
        val packageName = packageOf(application)
            ?: return BillReviewForeground.Unknown("application_root_unavailable")
        return if (packageName in SYSTEM_PACKAGES) {
            BillReviewForeground.Unknown("system_window")
        } else {
            BillReviewForeground.Application(packageName)
        }
    }

    @Suppress("DEPRECATION")
    private fun packageOf(window: AccessibilityWindowInfo, cache: MutableMap<Int, String?>): String? {
        if (window.id !in cache) {
            val root = window.root
            cache[window.id] = try { root?.packageName?.toString()?.takeIf { it.isNotBlank() } } finally {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) root?.recycle()
            }
        }
        return cache[window.id]
    }

    private fun isObstructing(
        window: AccessibilityWindowInfo,
        packageOf: (AccessibilityWindowInfo) -> String?
    ): Boolean = when (window.type) {
        AccessibilityWindowInfo.TYPE_SYSTEM -> window.isActive || window.isFocused
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ->
            (window.isActive || window.isFocused) && packageOf(window) != ownPackage
        else -> false // IME and our overlay do not replace the underlying application.
    }

    @Suppress("DEPRECATION")
    private fun overlayParent(
        window: AccessibilityWindowInfo,
        windows: List<AccessibilityWindowInfo>,
        packageOf: (AccessibilityWindowInfo) -> String?
    ): OverlayParent {
        val acquiredParents = mutableListOf<AccessibilityWindowInfo>()
        try {
            var parent = window.parent ?: return OverlayParent.Other
            repeat(MAX_PARENT_DEPTH) {
                acquiredParents += parent
                val knownParent = windows.firstOrNull { it.id == parent.id } ?: parent
                if (knownParent.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                    return when (packageOf(knownParent)) {
                        ownPackage -> OverlayParent.Own
                        null -> OverlayParent.Unknown
                        else -> OverlayParent.Other
                    }
                }
                parent = knownParent.parent ?: return OverlayParent.Other
            }
            return OverlayParent.Unknown
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                // Platform parent queries return owned copies; a local test provider may share list objects.
                acquiredParents.filter { parent -> windows.none { it === parent } }.forEach { it.recycle() }
            }
        }
    }

    private enum class OverlayParent { Own, Other, Unknown }

    private companion object {
        const val MAX_PARENT_DEPTH = 8
        val SYSTEM_PACKAGES = setOf("android", "com.android.systemui")
    }
}

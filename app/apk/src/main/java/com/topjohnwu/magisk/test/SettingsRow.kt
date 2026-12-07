package com.topjohnwu.magisk.test

import android.app.UiAutomation
import android.graphics.Rect
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.uiautomator.UiDevice
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

private data class SettingsViewport(val bounds: Rect, val labels: List<Pair<String, Int>>, val rowVisible: Boolean)

@Suppress("DEPRECATION") // Accessibility nodes must be recycled before API 33.
private fun UiAutomation.settingsViewport(pkg: String, title: String, summary: String): SettingsViewport? {
    val root = rootInActiveWindow ?: return null
    var viewport: Rect? = null
    val labels = mutableListOf<Pair<String, Int>>()
    var titleRow: Rect? = null
    var summaryRow: Rect? = null

    fun read(node: AccessibilityNodeInfo, inList: Boolean, enclosingRow: Rect?) {
        if (!node.isVisibleToUser || node.packageName?.toString() != pkg) return
        val isList = node.className == "android.widget.ScrollView" && node.isScrollable && viewport == null
        if (isList) viewport = Rect().also(node::getBoundsInScreen)
        val inside = inList || isList
        var row = enclosingRow
        if (inside) {
            if (node.isClickable) row = if (node.isEnabled) Rect().also(node::getBoundsInScreen) else null
            val text = node.text?.toString()
            if (!text.isNullOrEmpty()) {
                val bounds = Rect().also(node::getBoundsInScreen)
                if (Rect.intersects(viewport!!, bounds)) {
                    labels.add(text to bounds.bottom)
                    if (text == title) titleRow = row
                    if (text == summary) summaryRow = row
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try { read(child, inside, row) } finally { child.recycle() }
        }
    }
    try { read(root, false, null) } finally { root.recycle() }
    val bounds = viewport ?: return null
    val row = titleRow
    val visible = row != null && row === summaryRow && bounds.contains(row) &&
        row.top > bounds.top && row.bottom < bounds.bottom
    return SettingsViewport(bounds, labels, visible)
}

internal fun assertSettingsRow(
    device: UiDevice, automation: UiAutomation, pkg: String, title: String,
    summary: String, firstSection: String, density: Float,
) {
    val deadline = SystemClock.uptimeMillis() + 10000
    var towardsTop = true
    var view = automation.settingsViewport(pkg, title, summary)
    while (SystemClock.uptimeMillis() < deadline) {
        val before = view
        if (before == null) {
            SystemClock.sleep(75)
            view = automation.settingsViewport(pkg, title, summary)
            continue
        }
        if (before.rowVisible) return
        if (before.labels.any { it.first == firstSection }) towardsTop = false

        // Rewind a lower, restored viewport towards the known heading, then search in small steps.
        val bounds = before.bounds
        val distance = if (towardsTop) minOf((280 * density).roundToInt(), bounds.height() * 2 / 3)
            else minOf((140 * density).roundToInt(), bounds.height() / 3)
        val duration = if (towardsTop) 350 else 650
        val start = if (towardsTop) bounds.top + bounds.height() / 4 else bounds.bottom - bounds.height() / 4
        val end = if (towardsTop) start + distance else start - distance
        AutoCloseInputStream(automation.executeShellCommand(
            "input swipe ${bounds.centerX()} $start ${bounds.centerX()} $end $duration"
        )).use { it.readBytes() }

        // Compose can omit scroll events. Wait for the visible labels and their positions to settle.
        val settleBy = minOf(deadline, SystemClock.uptimeMillis() + 800)
        var previous: SettingsViewport? = null
        do {
            view = automation.settingsViewport(pkg, title, summary)
            if (view != null && view == previous && view.labels != before.labels) break
            previous = view
            SystemClock.sleep(70)
        } while (SystemClock.uptimeMillis() < settleBy)
        if (view?.rowVisible == true) return
        if (view?.labels == before.labels) {
            if (!towardsTop) break
            towardsTop = false
        }
    }
    val hierarchy = ByteArrayOutputStream().also { device.dumpWindowHierarchy(it) }
    throw AssertionError("Missing fully visible Settings row '$title' with summary '$summary'; " +
        "viewport=${view?.bounds}, visible=${view?.labels}: ${hierarchy.toString("UTF-8")}")
}

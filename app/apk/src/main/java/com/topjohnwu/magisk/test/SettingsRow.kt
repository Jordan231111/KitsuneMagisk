package com.topjohnwu.magisk.test

import android.app.UiAutomation
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.descendants
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.topjohnwu.magisk.core.AppContext
import java.io.ByteArrayOutputStream

private data class ListViewport(
    val bounds: Rect, val labels: List<Pair<String, Int>>, val readable: Boolean, val partial: Boolean,
)

private class ClickableRow(val node: AccessibilityNodeInfo, val bounds: Rect)

private fun AccessibilityNodeInfo.bounds() = Rect().also(::getBoundsInScreen)

// Android clips accessibility bounds at the viewport. Check the labels themselves:
// a row may lose its padding while all of its text remains visible.
private fun Rect.showsText(text: Rect?) =
    text != null && !text.isEmpty && contains(text) && text.top > top && text.bottom < bottom

private fun AccessibilityNodeInfo.isVerticalList() = className == "android.widget.ScrollView" ||
    actionList.contains(AccessibilityAction.ACTION_SCROLL_UP) || actionList.contains(AccessibilityAction.ACTION_SCROLL_DOWN)

@Suppress("DEPRECATION") // Nodes need recycling on older releases.
private fun AccessibilityNodeInfo.visit(pkg: String, parentRow: ClickableRow? = null,
    action: (AccessibilityNodeInfo, ClickableRow?) -> Boolean): Boolean {
    if (!isVisibleToUser || packageName?.toString() != pkg) return false
    val row = if (isClickable) takeIf { it.isEnabled }?.let { ClickableRow(it, it.bounds()) } else parentRow
    if (action(this, row)) return true
    for (i in 0 until childCount) {
        val child = getChild(i) ?: continue
        try { if (child.visit(pkg, row, action)) return true } finally { child.recycle() }
    }
    return false
}

internal fun UiAutomation.refreshWindow() {
    // Compose can finish scrolling without invalidating cached node bounds on the automation client.
    if (Build.VERSION.SDK_INT >= 34) clearCache() else serviceInfo = serviceInfo
}

@Suppress("DEPRECATION")
private fun UiAutomation.visitList(pkg: String, action: (AccessibilityNodeInfo, ClickableRow?) -> Boolean): Boolean {
    refreshWindow()
    val root = rootInActiveWindow ?: return false
    var list: AccessibilityNodeInfo? = null
    try {
        root.visit(pkg) { node, _ ->
            if (node.isVerticalList()) list = AccessibilityNodeInfo.obtain(node)
            list != null
        }
        // On a large display a fully visible list may expose no scroll actions.
        return (list ?: root).visit(pkg, action = action)
    } finally {
        list?.recycle()
        root.recycle()
    }
}

private fun UiAutomation.viewport(pkg: String, title: String, summary: String?, needsButton: Boolean): ListViewport? {
    var viewport: Rect? = null
    var titleBounds: Rect? = null
    var summaryBounds: Rect? = null
    var titleRow: Rect? = null
    var summaryRow: Rect? = null
    val labels = mutableListOf<Pair<String, Int>>()
    visitList(pkg) { node, row ->
        if (viewport == null) viewport = node.bounds()
        val text = node.text?.toString()
        if (!text.isNullOrEmpty()) {
            val bounds = node.bounds()
            labels.add(text to bounds.bottom)
            if (text == title && titleBounds == null) {
                titleBounds = bounds
                titleRow = row?.bounds
            }
            if (text == summary && summaryBounds == null) {
                summaryBounds = bounds
                summaryRow = row?.bounds
            }
        }
        false
    }
    val bounds = viewport ?: return null
    val readable = bounds.showsText(titleBounds) && when {
        summary != null -> titleRow != null && titleRow === summaryRow && bounds.showsText(summaryBounds)
        needsButton -> titleRow != null
        else -> true
    }
    return ListViewport(bounds, labels, readable, titleBounds != null || summaryBounds != null)
}

private fun UiAutomation.scrollList(pkg: String, forward: Boolean): Boolean {
    val direction = if (forward) AccessibilityAction.ACTION_SCROLL_DOWN else AccessibilityAction.ACTION_SCROLL_UP
    val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
    val arguments = Bundle().apply {
        if (Build.VERSION.SDK_INT >= 35) putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT, 0.4f)
    }
    return visitList(pkg) { node, _ ->
        node.actionList.contains(direction) && node.performAction(action, arguments)
    }
}

@Suppress("DEPRECATION")
private fun UiAutomation.actOnLabel(pkg: String, title: String, summary: String?, action: AccessibilityAction): Boolean =
    visitList(pkg) { node, row ->
        val text = node.text?.toString()
        if (text == null || (text != title && text != summary)) return@visitList false
        if (row != null) return@visitList row.node.performAction(action.id)
        if (action != AccessibilityAction.ACTION_SHOW_ON_SCREEN) return@visitList false
        // Bringing a clipped text node into view can leave it flush with the viewport.
        // The containing card includes the full label and its padding.
        val card = node.parent ?: return@visitList false
        try { card.performAction(action.id) } finally { card.recycle() }
    }

private fun SemanticsNode.scrollVerticalList(distance: Float): Boolean {
    if (!boundsInWindow.isEmpty &&
        config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null &&
        config.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f, distance) == true) {
        return true
    }
    return children.any { it.scrollVerticalList(distance) }
}

private fun scrollClippedRow(view: ListViewport, title: String, summary: String?): Boolean {
    val edge = view.labels.firstOrNull { it.first == title || it.first == summary }?.second ?: return false
    val distance = (edge - view.bounds.centerY()).toFloat()
    if (distance == 0f) return false
    var moved = false
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        val content = AppContext.foregroundActivity?.findViewById<ViewGroup>(android.R.id.content)
            ?: return@runOnMainSync
        moved = content.descendants.filterIsInstance<RootForTest>().any {
            it.semanticsOwner.rootSemanticsNode.scrollVerticalList(distance)
        }
    }
    return moved
}

private fun UiDevice.centerClippedLabel(view: ListViewport, title: String, summary: String?): Boolean {
    val edge = view.labels.firstOrNull { it.first == title || it.first == summary }?.second ?: return false
    val bounds = view.bounds
    // A full-page accessibility scroll can skip the other half of a clipped row.
    val delta = bounds.height() / 6 * if (edge > bounds.centerY()) 1 else -1
    return swipe(bounds.centerX(), bounds.centerY() + delta, bounds.centerX(), bounds.centerY() - delta, 80)
}

private fun findListItem(
    device: UiDevice, automation: UiAutomation, pkg: String, title: String,
    summary: String? = null, firstSection: String? = null, click: Boolean = false,
) {
    val deadline = SystemClock.uptimeMillis() + 10000
    var towardsTop = true
    var lastSwipe: ListViewport? = null
    var view = automation.viewport(pkg, title, summary, click)
    while (SystemClock.uptimeMillis() < deadline) {
        val before = view
        if (before == null) {
            SystemClock.sleep(75)
            view = automation.viewport(pkg, title, summary, click)
            continue
        }
        if (before.readable) {
            if (!click || automation.actOnLabel(pkg, title, null, AccessibilityAction.ACTION_CLICK)) return
        }
        if (before.labels.any { it.first == firstSection }) towardsTop = false
        // API 24 can accept a swipe without moving the clipped row. Use the list's
        // scroll action once, then require a fresh accessibility read as usual.
        if (before.partial && before == lastSwipe && scrollClippedRow(before, title, summary)) {
            lastSwipe = null
            SystemClock.sleep(70)
            view = automation.viewport(pkg, title, summary, click)
            continue
        }
        if (before.partial && automation.actOnLabel(pkg, title, summary, AccessibilityAction.ACTION_SHOW_ON_SCREEN)) {
            val settleBy = minOf(deadline, SystemClock.uptimeMillis() + 800)
            do {
                SystemClock.sleep(70)
                view = automation.viewport(pkg, title, summary, click)
            } while (view?.readable != true && SystemClock.uptimeMillis() < settleBy)
            if (view?.readable == true) continue
        }
        // Home is anchored at its App item. During a retry its status text briefly disappears.
        val current = view ?: continue
        if (firstSection != null) {
            lastSwipe = if (device.centerClippedLabel(current, title, summary)) current else null
            if (lastSwipe == null && !automation.scrollList(pkg, !towardsTop)) {
                // A new tab may not yet expose scroll actions.
                towardsTop = !towardsTop
            }
        }
        val settleBy = minOf(deadline, SystemClock.uptimeMillis() + 800)
        var previous: ListViewport? = null
        do {
            SystemClock.sleep(70)
            view = automation.viewport(pkg, title, summary, click)
            if (view != null && view == previous && view.labels != before.labels) break
            previous = view
        } while (SystemClock.uptimeMillis() < settleBy)
    }
    val hierarchy = ByteArrayOutputStream().also { device.dumpWindowHierarchy(it) }
    throw AssertionError("Missing fully visible '$title' (summary=$summary); viewport=${view?.bounds}, " +
        "visible=${view?.labels}: ${hierarchy.toString("UTF-8")}")
}

internal fun assertSettingsRow(device: UiDevice, automation: UiAutomation, pkg: String,
    title: String, summary: String, firstSection: String) =
    findListItem(device, automation, pkg, title, summary, firstSection)

internal fun assertHomeLabel(device: UiDevice, automation: UiAutomation, pkg: String, label: String, click: Boolean = false) =
    findListItem(device, automation, pkg, label, click = click)

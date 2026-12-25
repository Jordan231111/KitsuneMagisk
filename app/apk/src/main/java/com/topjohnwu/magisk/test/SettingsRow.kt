package com.topjohnwu.magisk.test

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.SystemClock
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.cmp
import com.topjohnwu.magisk.ui.MainActivity
import com.topjohnwu.magisk.ui.component.MagiskDialog
import com.topjohnwu.magisk.ui.component.moduleColumns
import com.topjohnwu.magisk.ui.component.policyColumns
import java.io.ByteArrayOutputStream

// Android 7 can detach a freshly resumed window during Home. On Android 15+
// key injection may still be waiting when the launcher already has focus.
internal fun returnToLauncher(device: UiDevice, automation: UiAutomation) {
    val modern = Build.VERSION.SDK_INT >= 35
    if (!modern && Build.VERSION.SDK_INT !in 24..25) {
        device.pressHome()
        return
    }
    val launcher = checkNotNull(device.launcherPackageName)
    // Consecutive tests can both request Home. Do not enqueue a second transition
    // while the launcher is already active, just before starting Settings.
    if (modern) {
        automation.refreshWindow()
        if (automation.rootInActiveWindow?.packageName?.toString() != launcher) {
            check(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
                "Android rejected the Home action"
            }
        }
    } else {
        device.pressHome()
    }
    check(device.wait(Until.hasObject(By.pkg(launcher).depth(0)), 5000)) {
        val active = automation.rootInActiveWindow?.packageName
        "No depth-zero launcher window for $launcher within 5 s. " +
            "After the deadline the active window belonged to $active and the foreground package was ${device.currentPackageName}."
    }
    val deadline = SystemClock.uptimeMillis() + 5000
    automation.waitForIdle(500, 5000)
    if (modern) {
        // On Cuttlefish the launcher root can precede the focus transfer.
        // Observe that same Home action within the existing idle deadline.
        while (true) {
            automation.refreshWindow()
            val active = automation.rootInActiveWindow?.packageName?.toString()
            if (active == launcher) return
            check(SystemClock.uptimeMillis() < deadline) {
                "Expected $launcher in the foreground, found $active"
            }
            SystemClock.sleep(50)
        }
    }
}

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

// During a short consent window, a single unrelated system root can block
// UiDevice's all-window lookup for longer than the prompt is on screen.
@Suppress("DEPRECATION")
internal fun UiAutomation.awaitActiveText(pkg: String, text: String, timeoutMs: Long): Boolean {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    do {
        refreshWindow()
        val root = rootInActiveWindow
        if (root != null) {
            try {
                if (root.visit(pkg) { node, _ ->
                        node.text?.toString() == text && !node.bounds().isEmpty
                    }) return true
            } finally {
                root.recycle()
            }
        }
        if (SystemClock.uptimeMillis() >= deadline) return false
        SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < deadline)
    return false
}

// A system window with no accessibility root can take seconds to query on
// Cuttlefish. Never search background windows for time-limited dialog controls.
@Suppress("DEPRECATION")
internal fun UiAutomation.activeDialogButton(
    pkg: String, message: String, button: String, deadline: Long
): Rect {
    var window: Int? = null
    var readyAt = Long.MAX_VALUE
    var previousBounds: Rect? = null
    do {
        refreshWindow()
        val root = rootInActiveWindow
        if (root != null) {
            try {
                var visible = false
                var bounds: Rect? = null
                root.visit(pkg) { node, row ->
                    when (node.text?.toString()) {
                        message -> visible = !node.bounds().isEmpty
                        button -> if (row != null && node.isEnabled && !row.bounds.isEmpty) {
                            bounds = row.bounds
                        }
                    }
                    visible && bounds != null
                }
                val now = SystemClock.uptimeMillis()
                if (visible) {
                    if (window == null) {
                        window = root.windowId
                        // Exercise the same consent guard on the harmless Settings dialog.
                        readyAt = now + 1200
                    }
                    if (window != root.windowId) throw AssertionError("The dialog changed during confirmation")
                    // A newly attached dialog can still move with the task animation.
                    val current = bounds
                    if (current != null && current == previousBounds && now in readyAt until deadline) {
                        return current
                    }
                    previousBounds = current
                } else {
                    previousBounds = null
                }
            } finally {
                root.recycle()
            }
        } else {
            previousBounds = null
        }
        SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < deadline)
    throw AssertionError(if (window == null) "Dialog message must be visible in $pkg"
        else "Dialog control '$button' must be enabled and accessible in $pkg")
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
        if (firstSection != null && !device.centerClippedLabel(current, title, summary) &&
            !automation.scrollList(pkg, !towardsTop)) {
            // The tab can be selected before the list exposes any scroll actions.
            // Re-read the window below before trying the other direction.
            towardsTop = !towardsTop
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

// Exercise both production column policies in a measured Compose hierarchy.
// Vary constraints locally so even a narrow API 23 guest can exercise a rail width.
private fun assertGridAnchors() {
    val runner = InstrumentationRegistry.getInstrumentation()
    val width = mutableIntStateOf(300)
    val anchor = 120
    val policies = LazyGridState(anchor)
    val modules = LazyStaggeredGridState(anchor)
    val views = mutableListOf<ComposeView>()
    try {
        runner.runOnMainSync {
            val parent = checkNotNull(AppContext.foregroundActivity)
                .findViewById<ViewGroup>(android.R.id.content)
            val view = ComposeView(parent.context)
            views.add(view)
            view.setContent {
                Box {
                    val size = Modifier.requiredSize(width.intValue.dp, 160.dp)
                    LazyVerticalGrid(columns = policyColumns, state = policies, modifier = size) {
                        items(500, key = { it }) { Box(Modifier.height(48.dp)) }
                    }
                    LazyVerticalStaggeredGrid(columns = moduleColumns, state = modules, modifier = size) {
                        items(500, key = { it }) { Box(Modifier.height((44 + it % 3 * 4).dp)) }
                    }
                }
            }
            parent.addView(view)
        }
        for ((dp, columns) in listOf(300 to 1, 800 to 2, 300 to 1)) {
            runner.runOnMainSync { width.intValue = dp }
            val deadline = SystemClock.uptimeMillis() + 5000
            var measured = false
            do {
                runner.runOnMainSync {
                    val rows = policies.layoutInfo.visibleItemsInfo
                    val cards = modules.layoutInfo.visibleItemsInfo
                    measured = rows.map { it.column }.distinct().size == columns &&
                        cards.map { it.lane }.distinct().size == columns &&
                        rows.any { it.key == anchor } && cards.any { it.key == anchor }
                }
                if (!measured) SystemClock.sleep(25)
            } while (!measured && SystemClock.uptimeMillis() < deadline)
            check(measured) { "Lost the visible item or wrong column count at $dp dp" }
        }
    } finally {
        runner.runOnMainSync {
            views.forEach {
                (it.parent as? ViewGroup)?.removeView(it)
                it.disposeComposition()
            }
        }
    }
}

internal fun assertDialogActionWrapping() {
    val runner = InstrumentationRegistry.getInstrumentation()
    val automation = runner.uiAutomation
    val device = UiDevice.getInstance(runner)
    val context = runner.targetContext
    val pkg = context.packageName
    val component = MainActivity::class.java.cmp(pkg).flattenToString()
    // The German uninstall labels exceed the 224 dp available at 320 dp.
    // Render only the shared dialog, with no operation behind either button.
    val dismiss = "Image wiederherstellen"
    val confirm = "Vollständig deinstallieren"
    val message = "Dialog layout test"
    var fixture: ComposeView? = null
    returnToLauncher(device, automation)
    try {
        val launch = AutoCloseInputStream(automation.executeShellCommand(
            "am start -W -n $component -a ${Intent.ACTION_APPLICATION_PREFERENCES}"
        )).reader().use { it.readText() }
        val settings = By.selected(true).hasDescendant(By.text(context.getString(R.string.settings)))
        check(device.wait(Until.hasObject(settings), 10000)) { "Settings did not open: $launch" }
        assertGridAnchors()
        runner.runOnMainSync {
            val content = AppContext.foregroundActivity?.findViewById<ViewGroup>(android.R.id.content)
                ?: return@runOnMainSync
            fixture = ComposeView(content.context).apply {
                setContent {
                    MagiskDialog(
                        modifier = Modifier.width(320.dp),
                        onDismissRequest = {},
                        dismissText = dismiss,
                        onDismiss = {},
                        confirmText = confirm,
                        onConfirm = {},
                        scrollable = true,
                    ) { Text(message) }
                }
                content.addView(this)
            }
        }
        checkNotNull(fixture) { "No foreground activity for the dialog" }
        val deadline = SystemClock.uptimeMillis() + 10000
        val first = automation.activeDialogButton(pkg, message, dismiss, deadline)
        val second = automation.activeDialogButton(pkg, message, confirm, deadline)
        check(first.bottom <= second.top) { "Long actions must wrap in order: $first, $second" }
    } finally {
        runner.runOnMainSync {
            fixture?.let { view ->
                (view.parent as? ViewGroup)?.removeView(view)
                view.disposeComposition()
            }
        }
        returnToLauncher(device, automation)
    }
}

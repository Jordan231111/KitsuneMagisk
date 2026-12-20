package com.topjohnwu.magisk.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey

class Navigator private constructor(val backStack: NavBackStack<NavKey>) {
    constructor(initialKey: NavKey) : this(NavBackStack(initialKey))

    val hasOperation: Boolean
        get() = backStack.any { it is Route.Flash || it is Route.Action }

    fun push(key: NavKey) {
        // A different request can arrive during a transition or a permission prompt.
        if (hasOperation) return
        // Ignore pushing the screen that is already on top (e.g. a double tap, or the same
        // request delivered twice). Both copies would get the same content key, so they would
        // share one ViewModel and saved state, and need two back presses to leave.
        if (backStack.lastOrNull() == key) return
        backStack.add(key)
    }

    fun pop(): Boolean {
        // Never remove the root: NavDisplay requires a non-empty back stack, and a screen's
        // back button stays clickable during its exit animation, so it can be tapped again
        if (backStack.size <= 1) return false
        backStack.removeAt(backStack.lastIndex)
        return true
    }

    fun current(): NavKey? = backStack.lastOrNull()

    companion object {
        val Saver: Saver<Navigator, Any> = listSaver(
            save = { navigator -> navigator.backStack.toList() },
            restore = { savedList ->
                val stack = NavBackStack<NavKey>()
                if (savedList.isNotEmpty()) {
                    stack.addAll(savedList)
                } else {
                    stack.add(Route.Main)
                }
                Navigator(stack)
            }
        )
    }
}

@Composable
fun rememberNavigator(startRoute: NavKey): Navigator {
    return rememberSaveable(startRoute, saver = Navigator.Saver) {
        Navigator(startRoute)
    }
}

val LocalNavigator = staticCompositionLocalOf<Navigator> {
    error("LocalNavigator not provided")
}

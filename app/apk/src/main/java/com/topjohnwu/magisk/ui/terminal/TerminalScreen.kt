package com.topjohnwu.magisk.ui.terminal

import android.graphics.Typeface
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import androidx.core.graphics.withTranslation
import com.topjohnwu.magisk.terminal.TerminalEmulator
import com.topjohnwu.magisk.ui.component.terminalHorizontalScrollbar
import com.topjohnwu.magisk.ui.component.terminalScrollbar
import kotlin.math.max

private const val MIN_TERMINAL_COLUMNS = 256

// A wheel or trackpad event can be much smaller than a terminal row.
internal class TerminalScroll {
    private var pixels = 0f
    var topRow by mutableIntStateOf(0)
        private set

    fun jump(row: Int, lineHeight: Float) {
        topRow = row
        pixels = -row * lineHeight
    }

    fun consume(delta: Float, lineHeight: Float, available: Int): Float {
        val old = pixels
        pixels = (old + delta).coerceIn(0f, available * lineHeight)
        topRow = -(pixels / lineHeight).toInt()
        return pixels - old
    }
}

@Composable
fun TerminalScreen(
    modifier: Modifier = Modifier,
    onEmulatorCreated: (TerminalEmulator) -> Unit = {},
    retainedEmulator: TerminalEmulator? = null,
) {
    val density = LocalDensity.current
    val renderer = remember(density) {
        val textSizePx = with(density) { 12.sp.toPx().toInt() }
        TerminalRenderer(textSizePx, Typeface.MONOSPACE)
    }

    var emulator by remember { mutableStateOf(retainedEmulator) }
    var updateTick by remember { mutableIntStateOf(0) }
    val scroll = remember { TerminalScroll() }
    var scrollX by remember { mutableFloatStateOf(0f) }

    BoxWithConstraints(modifier = modifier) {
        val widthPx = constraints.maxWidth.toFloat()
        val heightPx = constraints.maxHeight.toFloat()
        val visibleCols = max(4, (widthPx / renderer.fontWidth).toInt())
        val cols = max(MIN_TERMINAL_COLUMNS, visibleCols)
        val rows = max(4, ((heightPx - renderer.fontLineSpacingAndAscent) / renderer.fontLineSpacing).toInt())
        val lineHeight = renderer.fontLineSpacing.toFloat()

        @Suppress("UNUSED_EXPRESSION")
        updateTick
        val maxUsedCol = emulator?.maxUsedColumn ?: 0
        val contentWidthPx = maxOf(widthPx, (maxUsedCol + 2) * renderer.fontWidth)
        val maxScrollX = maxOf(0f, contentWidthPx - widthPx)

        LaunchedEffect(cols, rows, renderer) {
            scroll.jump(scroll.topRow, lineHeight)
            val emu = emulator ?: TerminalEmulator(cols, rows, renderer.fontWidth.toInt(), renderer.fontLineSpacing, null)
            fun refresh() {
                scroll.consume(0f, lineHeight, emu.screen.activeTranscriptRows)
                updateTick++
            }
            emu.onScreenUpdate = { refresh() }
            emu.resize(cols, rows, renderer.fontWidth.toInt(), renderer.fontLineSpacing)
            refresh()
            emulator = emu
            onEmulatorCreated(emu)
        }

        val attachedEmulator = emulator
        androidx.compose.runtime.DisposableEffect(attachedEmulator) {
            onDispose { attachedEmulator?.onScreenUpdate = null }
        }

        LaunchedEffect(maxScrollX) {
            scrollX = scrollX.coerceIn(0f, maxScrollX)
        }

        val activeTranscriptRows = emulator?.screen?.activeTranscriptRows ?: 0
        val verticalScrollableState = rememberScrollableState { delta ->
            val emu = emulator ?: return@rememberScrollableState 0f
            scroll.consume(delta, lineHeight, emu.screen.activeTranscriptRows)
        }

        val horizontalScrollableState = rememberScrollableState { delta ->
            val oldScrollX = scrollX
            val newScrollX = (scrollX - delta).coerceIn(0f, maxScrollX)
            scrollX = newScrollX
            -(newScrollX - oldScrollX)
        }

        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .background(Color.Black)
                .terminalScrollbar(
                    activeTranscriptRowsProvider = { activeTranscriptRows },
                    topRowProvider = { scroll.topRow },
                    visibleRows = rows,
                    onScrollToRow = { newRow ->
                        scroll.jump(newRow, lineHeight)
                    },
                    isScrollInProgress = verticalScrollableState.isScrollInProgress,
                )
                .terminalHorizontalScrollbar(
                    scrollXProvider = { scrollX },
                    maxScrollXProvider = { maxScrollX },
                    viewportWidth = widthPx,
                    onScrollToX = { newScrollX -> scrollX = newScrollX },
                    isScrollInProgress = horizontalScrollableState.isScrollInProgress,
                )
                .scrollable(
                    orientation = Orientation.Vertical,
                    state = verticalScrollableState
                )
                .scrollable(
                    orientation = Orientation.Horizontal,
                    state = horizontalScrollableState
                )
                .drawBehind {
                    @Suppress("UNUSED_EXPRESSION")
                    updateTick
                    val emu = emulator ?: return@drawBehind
                    drawIntoCanvas { canvas ->
                        canvas.nativeCanvas.withTranslation(-scrollX, 0f) {
                            renderer.render(emu, this, scroll.topRow, -1, -1, -1, -1)
                        }
                    }
                }
        )
    }
}

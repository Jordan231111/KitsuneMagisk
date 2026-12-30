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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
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

    var scrollX by mutableFloatStateOf(0f)
        private set
    var maxScrollX by mutableFloatStateOf(0f)
        private set

    fun updateWidth(usedColumns: Int, cellWidth: Float, viewportWidth: Float) {
        maxScrollX = ((usedColumns + 2) * cellWidth - viewportWidth).coerceAtLeast(0f)
        jumpToX(scrollX)
    }

    fun jumpToX(x: Float) {
        scrollX = x.coerceIn(0f, maxScrollX)
    }

    fun consumeX(delta: Float): Float {
        val old = scrollX
        jumpToX(old - delta)
        return old - scrollX
    }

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
    wrapToWindow: Boolean = false,
) {
    val density = LocalDensity.current
    val renderer = remember(density) {
        val textSizePx = with(density) { 12.sp.toPx().toInt() }
        TerminalRenderer(textSizePx, Typeface.MONOSPACE)
    }

    var updateTick by remember { mutableIntStateOf(0) }
    var transcriptRows by remember { mutableIntStateOf(0) }
    val scroll = remember { TerminalScroll() }

    BoxWithConstraints(modifier = modifier) {
        val widthPx = constraints.maxWidth.toFloat()
        val heightPx = constraints.maxHeight.toFloat()
        val visibleCols = max(4, (widthPx / renderer.fontWidth).toInt())
        val cols = if (wrapToWindow) visibleCols else max(MIN_TERMINAL_COLUMNS, visibleCols)
        val rows = max(4, ((heightPx - renderer.fontLineSpacingAndAscent) / renderer.fontLineSpacing).toInt())
        val lineHeight = renderer.fontLineSpacing.toFloat()

        val emulator = remember(retainedEmulator) {
            retainedEmulator ?: TerminalEmulator(cols, rows, renderer.fontWidth.toInt(), renderer.fontLineSpacing, null)
        }
        fun refresh() {
            val available = emulator.screen.activeTranscriptRows
            transcriptRows = available
            scroll.consume(0f, lineHeight, available)
            updateTick++
        }
        DisposableEffect(emulator, renderer) {
            val listener = ::refresh
            emulator.onScreenUpdate = listener
            onDispose {
                if (emulator.onScreenUpdate === listener) emulator.onScreenUpdate = null
            }
        }
        LaunchedEffect(emulator, cols, rows, renderer) {
            scroll.jump(scroll.topRow, lineHeight)
            emulator.resize(cols, rows, renderer.fontWidth.toInt(), renderer.fontLineSpacing)
            refresh()
            onEmulatorCreated(emulator)
        }
        // The widest row can change even when the viewport does not. Observe
        // output outside composition and coalesce bursts before scanning history.
        LaunchedEffect(emulator, widthPx, renderer) {
            snapshotFlow { updateTick }.collect {
                scroll.updateWidth(emulator.maxUsedColumn, renderer.fontWidth, widthPx)
            }
        }

        val verticalScrollableState = rememberScrollableState { delta ->
            scroll.consume(delta, lineHeight, transcriptRows)
        }
        val horizontalScrollableState = rememberScrollableState { delta -> scroll.consumeX(delta) }

        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .background(Color.Black)
                .terminalScrollbar(
                    activeTranscriptRowsProvider = { transcriptRows },
                    topRowProvider = { scroll.topRow },
                    visibleRows = rows,
                    onScrollToRow = { newRow ->
                        scroll.jump(newRow, lineHeight)
                    },
                    isScrollInProgress = verticalScrollableState.isScrollInProgress,
                )
                .terminalHorizontalScrollbar(
                    scrollXProvider = { scroll.scrollX },
                    maxScrollXProvider = { scroll.maxScrollX },
                    viewportWidth = widthPx,
                    onScrollToX = scroll::jumpToX,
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
                    drawIntoCanvas { canvas ->
                        canvas.nativeCanvas.withTranslation(-scroll.scrollX, 0f) {
                            renderer.render(emulator, this, scroll.topRow, -1, -1, -1, -1)
                        }
                    }
                }
        )
    }
}

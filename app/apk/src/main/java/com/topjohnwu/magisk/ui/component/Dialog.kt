package com.topjohnwu.magisk.ui.component

import android.widget.TextView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.di.ServiceLocator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlinx.coroutines.CancellationException

sealed interface ConfirmResult {
    data object Confirmed : ConfirmResult
    data object Canceled : ConfirmResult
}

data class DialogVisuals(
    val title: String = "",
    val content: String? = null,
    val markdown: Boolean = false,
    val confirm: String? = null,
    val dismiss: String? = null,
)

interface LoadingDialogHandle {
    suspend fun <R> withLoading(block: suspend () -> R): R
}

interface ConfirmDialogHandle {
    fun showConfirm(
        title: String,
        content: String? = null,
        markdown: Boolean = false,
        confirm: String? = null,
        dismiss: String? = null
    )

    suspend fun awaitConfirm(
        title: String,
        content: String? = null,
        markdown: Boolean = false,
        confirm: String? = null,
        dismiss: String? = null
    ): ConfirmResult
}

private class LoadingDialogHandleImpl(
    private val visible: MutableState<Boolean>,
    private val coroutineScope: CoroutineScope
) : LoadingDialogHandle {
    override suspend fun <R> withLoading(block: suspend () -> R): R {
        return coroutineScope.async {
            try {
                visible.value = true
                block()
            } finally {
                visible.value = false
            }
        }.await()
    }
}

internal class ConfirmDialogHandleImpl : ConfirmDialogHandle {
    // The displayed request owns its result. Two identical labels can refer to
    // different documents, so a late click must match by identity.
    class Request(val visuals: DialogVisuals, val result: CompletableDeferred<ConfirmResult>? = null)

    var pending by mutableStateOf<Request?>(null)
        private set

    private fun present(request: Request) {
        val previous = pending
        pending = request
        previous?.result?.complete(ConfirmResult.Canceled)
    }

    fun resolve(request: Request, result: ConfirmResult): Boolean {
        if (pending !== request) return false
        pending = null
        return request.result?.complete(result) ?: true
    }

    override fun showConfirm(
        title: String,
        content: String?,
        markdown: Boolean,
        confirm: String?,
        dismiss: String?
    ) {
        present(Request(DialogVisuals(title, content, markdown, confirm, dismiss)))
    }

    override suspend fun awaitConfirm(
        title: String,
        content: String?,
        markdown: Boolean,
        confirm: String?,
        dismiss: String?
    ): ConfirmResult {
        val reply = CompletableDeferred<ConfirmResult>()
        val request = Request(DialogVisuals(title, content, markdown, confirm, dismiss), reply)
        present(request)
        return try {
            reply.await()
        } finally {
            if (pending === request) pending = null
            reply.cancel()
        }
    }
}

interface ConfirmCallback {
    val onConfirm: (() -> Unit)?
    val onDismiss: (() -> Unit)?
}

@Composable
fun rememberConfirmCallback(
    onConfirm: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null
): ConfirmCallback {
    val currentOnConfirm by rememberUpdatedState(onConfirm)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    return remember {
        object : ConfirmCallback {
            override val onConfirm get() = currentOnConfirm
            override val onDismiss get() = currentOnDismiss
        }
    }
}

@Composable
fun rememberLoadingDialog(): LoadingDialogHandle {
    val visible = remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LoadingDialog(visible = visible.value)
    return remember { LoadingDialogHandleImpl(visible, scope) }
}

@Composable
fun rememberConfirmDialog(
    onConfirm: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null
): ConfirmDialogHandle {
    return rememberConfirmDialog(rememberConfirmCallback(onConfirm, onDismiss))
}

@Composable
fun rememberConfirmDialog(callback: ConfirmCallback): ConfirmDialogHandle {
    // Restore the original operation at the caller, never a bare visible flag.
    val handle = remember { ConfirmDialogHandleImpl() }
    handle.pending?.let { request ->
        key(request) {
            ConfirmDialogContent(
                visuals = request.visuals,
                confirm = {
                    if (handle.resolve(request, ConfirmResult.Confirmed)) callback.onConfirm?.invoke()
                },
                dismiss = {
                    if (handle.resolve(request, ConfirmResult.Canceled)) callback.onDismiss?.invoke()
                }
            )
        }
    }

    return handle
}

@Composable
fun LoadingDialog(
    visible: Boolean,
    modifier: Modifier = Modifier
) {
    if (visible) {
        Dialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
                modifier = modifier.widthIn(max = 320.dp)
            ) {
                Box(
                    modifier = Modifier.padding(24.dp).fillMaxWidth(),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Start,
                    ) {
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            modifier = Modifier.padding(start = 16.dp),
                            text = stringResource(R.string.loading),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MagiskDialog(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    dismissOnClickOutside: Boolean = true,
    dismissOnBackPress: Boolean = true,
    title: @Composable (() -> Unit)? = null,
    confirmButton: @Composable (() -> Unit)? = null,
    dismissButton: @Composable (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    AlertDialog(
        properties = DialogProperties(
            dismissOnClickOutside = dismissOnClickOutside,
            dismissOnBackPress = dismissOnBackPress,
            usePlatformDefaultWidth = false
        ),
        modifier = modifier
            .windowInsetsPadding(WindowInsets.systemBars)
            .padding(horizontal = 24.dp, vertical = 24.dp)
            .widthIn(max = 560.dp),
        onDismissRequest = onDismissRequest,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = title,
        text = {
            ProvideTextStyle(value = MaterialTheme.typography.bodyMedium) {
                content()
            }
        },
        confirmButton = {
            confirmButton?.invoke()
        },
        dismissButton = dismissButton?.let {
            { it() }
        }
    )
}

@Composable
fun MagiskDialog(
    onDismissRequest: () -> Unit,
    title: String? = null,
    modifier: Modifier = Modifier,
    dismissOnClickOutside: Boolean = true,
    dismissOnBackPress: Boolean = true,
    confirmText: String? = null,
    onConfirm: (() -> Unit)? = null,
    confirmEnabled: Boolean = true,
    dismissText: String? = null,
    onDismiss: (() -> Unit)? = null,
    neutralText: String? = null,
    onNeutral: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    MagiskDialog(
        onDismissRequest = onDismissRequest,
        title = if (!title.isNullOrEmpty()) {
            { Text(text = title, style = MaterialTheme.typography.titleLarge) }
        } else null,
        modifier = modifier,
        dismissOnClickOutside = dismissOnClickOutside,
        dismissOnBackPress = dismissOnBackPress,
        confirmButton = if (confirmText != null || onConfirm != null) {
            {
                TextButton(
                    onClick = { onConfirm?.invoke() },
                    enabled = confirmEnabled,
                ) {
                    Text(
                        text = confirmText ?: stringResource(android.R.string.ok),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        } else null,
        dismissButton = if (dismissText != null || onDismiss != null || neutralText != null || onNeutral != null) {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (onDismiss != null || dismissText != null) {
                        TextButton(onClick = { onDismiss?.invoke() }) {
                            Text(
                                text = dismissText ?: stringResource(android.R.string.cancel),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                    if (neutralText != null && onNeutral != null) {
                        if (onDismiss != null || dismissText != null) {
                            Spacer(Modifier.weight(1f))
                        }
                        TextButton(onClick = onNeutral) {
                            Text(
                                text = neutralText,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
            }
        } else null,
        content = content
    )
}

@Composable
fun ConfirmDialogContent(
    visuals: DialogVisuals,
    confirm: () -> Unit,
    dismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    MagiskDialog(
        modifier = modifier,
        onDismissRequest = dismiss,
        title = visuals.title,
        confirmText = visuals.confirm,
        onConfirm = confirm,
        dismissText = visuals.dismiss,
        onDismiss = dismiss,
    ) {
        visuals.content?.let { content ->
            if (visuals.markdown) {
                MarkdownText(content)
            } else {
                Text(text = content)
            }
        }
    }
}

@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    linkColor: Color = MaterialTheme.colorScheme.primary,
) {
    val contentColorArgb = color.toArgb()
    val linkColorArgb = linkColor.toArgb()
    AndroidView(
        factory = { context ->
            TextView(context).apply {
                setTextColor(contentColorArgb)
                setLinkTextColor(linkColorArgb)
                ServiceLocator.markwon.setMarkdown(this, text)
            }
        },
        update = { textView ->
            textView.setTextColor(contentColorArgb)
            textView.setLinkTextColor(linkColorArgb)
            ServiceLocator.markwon.setMarkdown(textView, text)
        },
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
fun MarkdownTextAsync(
    modifier: Modifier = Modifier,
    getMarkdownText: suspend () -> String
) {
    var mdText by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        try {
            mdText = withContext(Dispatchers.IO) { getMarkdownText() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e)
            error = true
        }
    }

    when {
        error -> Text(
            text = stringResource(R.string.download_file_error),
            modifier = modifier
        )
        mdText != null -> MarkdownText(text = mdText!!, modifier = modifier)
        else -> Box(
            modifier = modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator()
        }
    }
}

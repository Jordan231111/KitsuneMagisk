package com.topjohnwu.magisk.ui.surequest

import android.view.MotionEvent
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.accompanist.drawablepainter.rememberDrawablePainter
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.ui.component.MagiskDialog
import com.topjohnwu.magisk.ui.superuser.SharedUidBadge
import com.topjohnwu.magisk.core.R as CoreR

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SuRequestScreen(
    viewModel: SuRequestViewModel,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    if (!uiState.showUi) return

    val context = LocalContext.current
    val icon = uiState.icon
    val title = uiState.title
    val packageName = uiState.packageName
    val grantEnabled = uiState.grantEnabled
    val denyCountdown = uiState.denyCountdown
    val selectedPosition = uiState.selectedItemPosition
    val timeoutEntries = stringArrayResource(CoreR.array.allow_timeout).toList()
    val denyText = if (denyCountdown > 0) {
        "${stringResource(CoreR.string.deny)} ($denyCountdown)"
    } else {
        stringResource(CoreR.string.deny)
    }

    MagiskDialog(
        modifier = modifier,
        dismissOnClickOutside = false,
        onDismissRequest = viewModel::cancelRequest,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (icon != null) {
                    Image(
                        painter = rememberDrawablePainter(icon),
                        contentDescription = null,
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(Modifier.width(14.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = title,
                            modifier = Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (uiState.isSharedUid) {
                            Spacer(Modifier.width(6.dp))
                            SharedUidBadge()
                        }
                    }
                    uiState.userId?.let {
                        Text(stringResource(CoreR.string.su_user_label, it), style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        text = "\u2066$packageName\u2069",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = grantEnabled,
                onClick = { viewModel.grantPressed() },
                modifier = if (uiState.useTapjackProtection) {
                    Modifier.pointerInteropFilter { event ->
                        if (event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0 ||
                            event.flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED != 0
                        ) {
                            if (event.action == MotionEvent.ACTION_UP) {
                                context.toast(
                                    CoreR.string.touch_filtered_warning,
                                    Toast.LENGTH_SHORT
                                )
                            }
                            true
                        } else {
                            false
                        }
                    }
                } else Modifier
            ) {
                Text(
                    text = stringResource(CoreR.string.grant),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = { viewModel.denyPressed() }
            ) {
                Text(
                    text = denyText,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Text(
                    text = stringResource(if (uiState.restricted) CoreR.string.su_restricted_warning else CoreR.string.su_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                )
            }

            Spacer(Modifier.height(12.dp))
            Text(stringResource(CoreR.string.su_duration),
                Modifier.fillMaxWidth(), style = MaterialTheme.typography.labelLarge)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Stored indices follow the historical spinner, with Forever first.
                for (index in 1..timeoutEntries.size) {
                    val choice = index % timeoutEntries.size
                    FilterChip(
                        selected = selectedPosition == choice,
                        onClick = { viewModel.setSelectedItemPosition(choice) },
                        label = { Text(timeoutEntries[choice]) }
                    )
                }
            }
        }
    }
}

package com.topjohnwu.magisk.ui.settings

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.model.ColorMode
import com.topjohnwu.magisk.ui.ManagerPalette
import com.topjohnwu.magisk.ui.ThemeState
import com.topjohnwu.magisk.ui.component.MagiskDialog
import com.topjohnwu.magisk.ui.component.verticalScrollbar
import com.topjohnwu.magisk.ui.currentPalette
import com.topjohnwu.magisk.ui.paletteColors

@Composable
internal fun ThemePicker(onDismiss: () -> Unit) {
    val palettes = remember {
        buildList<ManagerPalette?> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(null)
            add(ManagerPalette.NEXT)
            addAll(ManagerPalette.entries.filter { it != ManagerPalette.NEXT })
        }
    }
    val mode = ThemeState.mode
    val index = palettes.indexOf(currentPalette)
    var draft by rememberSaveable { mutableIntStateOf(index) }
    val scroll = rememberLazyListState(initialFirstVisibleItemIndex = index)
    MagiskDialog(
        title = stringResource(R.string.section_theme),
        onDismissRequest = onDismiss,
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss,
        confirmText = stringResource(android.R.string.ok),
        onConfirm = {
            val choice = palettes[draft]
            ThemeState.select(ColorMode.forAppearance(mode.appearanceIndex, choice == null),
                choice ?: ThemeState.palette)
            onDismiss()
        }
    ) {
        LazyColumn(
            state = scroll,
            modifier = Modifier.selectableGroup().verticalScrollbar(scroll),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(palettes.size) { i ->
                val palette = palettes[i]
                val shape = MaterialTheme.shapes.medium
                val outline = if (i == draft) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outlineVariant
                Column(
                    Modifier.fillMaxWidth().border(if (i == draft) 2.dp else 1.dp, outline, shape)
                        .selectable(i == draft, role = Role.RadioButton, onClick = { draft = i })
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RadioButton(selected = i == draft, onClick = null)
                        Text(palette?.label ?: stringResource(R.string.theme_system_colors),
                            style = MaterialTheme.typography.titleSmall)
                    }
                    Row(Modifier.fillMaxWidth().clearAndSetSemantics {},
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (dark in listOf(false, true)) {
                            val colors = paletteColors(palette, dark)
                            Column(Modifier.weight(1f).background(colors.surface, MaterialTheme.shapes.small)
                                .padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(stringResource(if (dark) R.string.color_mode_dark else R.string.color_mode_light),
                                    color = colors.onSurface, style = MaterialTheme.typography.labelMedium)
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(stringResource(R.string.theme_sample), Modifier.background(colors.primary, CircleShape)
                                        .padding(horizontal = 10.dp, vertical = 3.dp),
                                        color = colors.onPrimary, style = MaterialTheme.typography.labelLarge)
                                    Box(Modifier.size(14.dp).background(colors.secondary, CircleShape))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

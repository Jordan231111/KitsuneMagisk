package com.topjohnwu.magisk.ui.flash

import android.content.ActivityNotFoundException
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.topjohnwu.magisk.R
import com.topjohnwu.magisk.core.tasks.FileInputControl
import com.topjohnwu.magisk.ui.component.rememberExternalStoragePermissionLauncher
import com.topjohnwu.magisk.ui.terminal.TerminalScreen
import com.topjohnwu.magisk.core.R as CoreR

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FlashScreen(
    viewModel: FlashViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val flashState by viewModel.flashState.collectAsStateWithLifecycle()
    val showReboot by viewModel.showReboot.collectAsStateWithLifecycle()
    val canCancelInput by viewModel.canCancelInput.collectAsStateWithLifecycle()
    val finished = flashState != FlashViewModel.State.FLASHING
    BackHandler(enabled = !finished) {}
    val prompt by viewModel.input.recoveryPrompt.collectAsStateWithLifecycle()
    if (!finished) prompt?.let { RecoveryDialog(viewModel.input, it) }
    val saveLog = rememberExternalStoragePermissionLauncher {
        viewModel.saveLog()
    }

    val statusText = stringResource(flashState.statusLabel(reading = canCancelInput))

    val output = viewModel.outputName?.takeIf { viewModel.isFileOperation && flashState == FlashViewModel.State.SUCCESS }
    com.topjohnwu.magisk.utils.LockOperationOrientation()
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("${stringResource(CoreR.string.flash_screen_title)} - $statusText") },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        enabled = finished,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(CoreR.string.back),
                        )
                    }
                },
                actions = {
                    if (canCancelInput && !finished) {
                        IconButton(onClick = viewModel::cancelInput) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(android.R.string.cancel))
                        }
                    }
                    if (finished) {
                        IconButton(
                            onClick = saveLog
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_save),
                                contentDescription = stringResource(CoreR.string.menuSaveLog),
                            )
                        }
                    }
                    if (flashState == FlashViewModel.State.SUCCESS && showReboot) {
                        IconButton(
                            onClick = { viewModel.restartPressed() }
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_restart),
                                contentDescription = stringResource(CoreR.string.reboot),
                            )
                        }
                    }
                },
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (output != null) {
                Column(Modifier.fillMaxWidth().heightIn(max = 148.dp)
                    .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(stringResource(CoreR.string.patch_saved), style = MaterialTheme.typography.bodyMedium)
                    SelectionContainer {
                        Text("\u2066$output\u2069", style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary)
                    }
                }
            } else if (flashState == FlashViewModel.State.SUCCESS && showReboot) {
                Text(stringResource(if (viewModel.flashAction == com.topjohnwu.magisk.core.Const.Value.FLASH_SYSTEM_MODE)
                    CoreR.string.system_mode_pending else CoreR.string.reboot_apply_change),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
            TerminalScreen(
                modifier = Modifier.fillMaxWidth().weight(1f),
                retainedEmulator = viewModel.emulator,
                wrapToWindow = viewModel.isFileOperation,
                onEmulatorCreated = { viewModel.onEmulatorCreated(it) },
            )
        }
    }
}

@Composable
private fun RecoveryDialog(input: FileInputControl, request: FileInputControl.RecoveryPrompt) {
    val context = LocalContext.current
    val target = request.review?.target
    var pickerUnavailable by remember(request) { mutableStateOf(false) }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) input.chooseFolder(request, uri)
    }
    // Recreating an erase prompt must never restore the typed confirmation.
    var confirmation by remember(request) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = input::cancel,
        title = {
            Text(stringResource(if (target == null) CoreR.string.recovery_patch_disk else CoreR.string.recovery_erase_drive))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (target == null) {
                    Text(stringResource(CoreR.string.recovery_patch_summary))
                    if (pickerUnavailable) {
                        Text(stringResource(CoreR.string.recovery_picker_error), Modifier.padding(top = 12.dp))
                    } else {
                        TextButton(onClick = {
                            try {
                                folder.launch(null)
                            } catch (_: ActivityNotFoundException) {
                                pickerUnavailable = true
                            }
                        }) {
                            Text(stringResource(CoreR.string.recovery_folder))
                        }
                    }
                } else {
                    val drive = target.attachment
                    Text(stringResource(CoreR.string.recovery_erase_summary))
                    Text(
                        stringResource(CoreR.string.recovery_drive_details, drive.vendorId, drive.productId,
                            Formatter.formatFileSize(context, target.blockCount * target.blockSize), drive.deviceName),
                        Modifier.padding(top = 12.dp)
                    )
                }
                Text(
                    stringResource(CoreR.string.recovery_image_details,
                        Formatter.formatFileSize(context, request.image.size), request.image.sha256),
                    Modifier.padding(top = 12.dp)
                )
                if (target != null) {
                    OutlinedTextField(
                        value = confirmation,
                        onValueChange = { confirmation = it.take(6) },
                        placeholder = { Text(FileInputControl.ERASE) },
                        singleLine = true,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                }
            }
        },
        confirmButton = {
            if (target == null) {
                if (request.usbAvailable) {
                    TextButton(onClick = { input.chooseOutput(request, usb = true) }) {
                        Text(stringResource(CoreR.string.recovery_review_usb))
                    }
                }
                TextButton(onClick = { input.chooseOutput(request, usb = false) }) {
                    Text(stringResource(CoreR.string.recovery_save_file))
                }
            } else {
                TextButton(
                    enabled = confirmation == FileInputControl.ERASE,
                    onClick = { input.confirmErase(request, confirmation) }
                ) {
                    Text(stringResource(CoreR.string.recovery_erase_drive))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = input::cancel) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}

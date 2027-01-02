package com.kairos.michael.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.kairos.michael.R
import com.kairos.michael.state.MichaelUiState
import com.kairos.michael.ui.components.IconBadge
import com.kairos.michael.ui.components.PassphraseField
import com.kairos.michael.ui.components.PassphraseHandle
import com.kairos.michael.ui.components.PrimaryActionButton
import com.kairos.michael.ui.components.PrivateTextField
import com.kairos.michael.ui.components.SecondaryActionButton
import com.kairos.michael.ui.components.rememberPassphraseHandle
import com.kairos.michael.ui.theme.AmberContainer
import com.kairos.michael.ui.theme.AmberSpark
import com.kairos.michael.ui.theme.IndigoContainer
import com.kairos.michael.ui.theme.IndigoGlow
import com.kairos.michael.ui.theme.SlateBorder
import com.kairos.michael.ui.theme.SlateSurface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ExportImportScreen(
    modifier: Modifier = Modifier,
    state: MichaelUiState,
    onConfigureAutoSync: (
        clientId: String,
        clientSecretHandle: PassphraseHandle,
        refreshTokenHandle: PassphraseHandle,
        manifestPublicKeyB64: String,
        syncHour: Int,
        passphrase: PassphraseHandle,
        onSuccess: () -> Unit
    ) -> Unit,
    onStageAndSyncNow: (PassphraseHandle) -> Unit,
    onImportSyncConfig: (PassphraseHandle) -> Unit,
    onDisconnectSync: () -> Unit,
    onRefreshSync: () -> Unit,
    onExport: (PassphraseHandle) -> Unit,
    onImport: (PassphraseHandle) -> Unit,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit
) {
    val autoSyncHandle = rememberPassphraseHandle()
    val clientSecretHandle = rememberPassphraseHandle()
    val refreshTokenHandle = rememberPassphraseHandle()
    val exportHandle = rememberPassphraseHandle()
    val importHandle = rememberPassphraseHandle()
    var showSetup by remember { mutableStateOf(false) }
    var clientId by remember { mutableStateOf("") }
    var manifestPubKeyB64 by remember { mutableStateOf("") }
    val syncStatus = state.syncStatus

    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text("ENCRYPTED SYNC", style = MaterialTheme.typography.labelSmall, color = AmberSpark)
                Text("Auto-Sync & Drive", style = MaterialTheme.typography.headlineSmall)
            }
            TextButton(onClick = onRefreshSync) {
                Text("Refresh", color = IndigoGlow)
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CryptoBadge("MCL1 / MCA1", Modifier.weight(1f))
            CryptoBadge("ECDSA P-256", Modifier.weight(1f))
            CryptoBadge("1 Backup Max", Modifier.weight(1f))
        }

        if (!state.statusMessage.isNullOrBlank()) {
            BannerCard(text = state.statusMessage, isError = false, onDismiss = onDismissMessage)
        }
        if (!state.errorMessage.isNullOrBlank()) {
            BannerCard(text = state.errorMessage, isError = true, onDismiss = onDismissMessage)
        }

        // Automated Daily Drive Sync + Adapter Updater Card
        Surface(
            color = SlateSurface,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, if (state.syncConfigured) IndigoGlow.copy(alpha = 0.55f) else SlateBorder, RoundedCornerShape(20.dp))
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        IconBadge(R.drawable.ic_sync, tint = AmberSpark, bgColor = AmberContainer)
                        Column {
                            Text("Daily Drive Auto-Sync", style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = syncStatus.stateLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (state.syncConfigured) IndigoGlow else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(IndigoContainer)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        val badgeText = when {
                            !state.syncConfigured -> "OFF"
                            syncStatus.remoteTrainState == "training" -> "TRAINING"
                            syncStatus.remoteTrainState == "error" -> "RETRY"
                            else -> "ON"
                        }
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (state.syncConfigured) AmberSpark else IndigoGlow
                        )
                    }
                }

                val lastSyncLabel = if (syncStatus.lastSyncAtMs > 0L) {
                    SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(syncStatus.lastSyncAtMs))
                } else "Never"

                Text(
                    text = "Last sync: $lastSyncLabel  •  Active adapter: ${syncStatus.activeAdapterVersion ?: "none"}  •  Backup: ${syncStatus.backupAdapterVersion ?: "none"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (syncStatus.remoteTrainState == "training" && syncStatus.remoteTrainUpdatedAtMs > 0L) {
                    val ts = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
                        .format(Date(syncStatus.remoteTrainUpdatedAtMs))
                    Text(
                        text = "Kaggle T4 training ongoing (updated $ts)",
                        style = MaterialTheme.typography.labelSmall,
                        color = AmberSpark
                    )
                } else if (syncStatus.remoteTrainState == "error") {
                    Text(
                        text = "Last Kaggle training run reported an error — check your private notebook.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                if (state.syncConfigured && !showSetup) {
                    PassphraseField(
                        handle = autoSyncHandle,
                        placeholder = "Export passphrase to stage fresh outbox"
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SecondaryActionButton(
                            text = "Disconnect",
                            onClick = onDisconnectSync,
                            enabled = !state.isBusy,
                            modifier = Modifier.weight(1f)
                        )
                        PrimaryActionButton(
                            text = "Sync Now",
                            onClick = { onStageAndSyncNow(autoSyncHandle) },
                            enabled = !state.isBusy,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    TextButton(onClick = { showSetup = true }) {
                        Text("Update OAuth credentials", color = IndigoGlow)
                    }
                } else {
                    Text(
                        text = "One-tap encrypted import (recommended): run `export-android-config` on your PC, copy `michael_sync_config.enc` via USB or Drive, type your export passphrase, and pick it below.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    PassphraseField(
                        handle = autoSyncHandle,
                        placeholder = "Dedicated export passphrase (min 10 chars)"
                    )
                    PrimaryActionButton(
                        text = "Import Sync Config (.enc)",
                        onClick = { onImportSyncConfig(autoSyncHandle) },
                        enabled = !state.isBusy,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "— or enter OAuth credentials manually (uses drive.file, stores only public verify key in Keystore) —",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    PrivateTextField(
                        value = clientId,
                        onValueChange = { clientId = it },
                        placeholder = "Google OAuth Client ID",
                        singleLine = true,
                        maxLength = 256
                    )
                    PassphraseField(
                        handle = clientSecretHandle,
                        placeholder = "Google OAuth Client Secret (masked)",
                        maxLength = 256
                    )
                    PassphraseField(
                        handle = refreshTokenHandle,
                        placeholder = "Google OAuth Refresh Token (masked)",
                        maxLength = 1024
                    )
                    PrivateTextField(
                        value = manifestPubKeyB64,
                        onValueChange = { manifestPubKeyB64 = it },
                        placeholder = "Manifest Public Key (base64 from oauth-setup)",
                        singleLine = true,
                        maxLength = 256
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (showSetup) {
                            SecondaryActionButton(
                                text = "Cancel",
                                onClick = { showSetup = false },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        SecondaryActionButton(
                            text = "Save Manual Setup",
                            onClick = {
                                onConfigureAutoSync(
                                    clientId,
                                    clientSecretHandle,
                                    refreshTokenHandle,
                                    manifestPubKeyB64,
                                    21,
                                    autoSyncHandle
                                ) {
                                    clientId = ""
                                    manifestPubKeyB64 = ""
                                    showSetup = false
                                }
                            },
                            enabled = !state.isBusy,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // Manual Offline Export Fallback
        Surface(
            color = SlateSurface,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, SlateBorder, RoundedCornerShape(20.dp))
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    IconBadge(R.drawable.ic_sync, tint = IndigoGlow, bgColor = IndigoContainer)
                    Column {
                        Text("Manual Export (Offline)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${state.answerCount} answers  •  ${state.dpoCount} DPO pairs",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                PassphraseField(handle = exportHandle, placeholder = "Export passphrase (min 10 chars)")
                if (state.isBusy) {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = AmberSpark)
                    }
                } else {
                    SecondaryActionButton(
                        text = "Export .jsonl.enc",
                        onClick = { onExport(exportHandle) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // Manual Import Fallback
        Surface(
            color = SlateSurface,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, SlateBorder, RoundedCornerShape(20.dp))
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    IconBadge(R.drawable.ic_shield_lock, tint = IndigoGlow, bgColor = IndigoContainer)
                    Column {
                        Text("Import into '${state.activePersonaId}'", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Verifies persona match & recomputes holdouts",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                PassphraseField(handle = importHandle, placeholder = "File passphrase (min 10 chars)")
                SecondaryActionButton(
                    text = "Choose Encrypted File",
                    onClick = { onImport(importHandle) },
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun CryptoBadge(label: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(SlateSurface)
            .border(1.dp, SlateBorder, RoundedCornerShape(10.dp))
            .padding(vertical = 8.dp, horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

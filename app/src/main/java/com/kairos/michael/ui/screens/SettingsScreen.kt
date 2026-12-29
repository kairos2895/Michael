package com.kairos.michael.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.kairos.michael.R
import com.kairos.michael.model.AppPreferences
import com.kairos.michael.state.MichaelUiState
import com.kairos.michael.ui.components.IconBadge
import com.kairos.michael.ui.components.PrimaryActionButton
import com.kairos.michael.ui.components.PrivateTextField
import com.kairos.michael.ui.components.SecondaryActionButton
import com.kairos.michael.ui.theme.AmberContainer
import com.kairos.michael.ui.theme.AmberSpark
import com.kairos.michael.ui.theme.CoralAlert
import com.kairos.michael.ui.theme.IndigoContainer
import com.kairos.michael.ui.theme.IndigoGlow
import com.kairos.michael.ui.theme.SlateBorder
import com.kairos.michael.ui.theme.SlateSurface

@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    state: MichaelUiState,
    hardwareBoundLock: Boolean,
    onUpdatePrefs: ((AppPreferences) -> AppPreferences) -> Unit,
    onCreatePersona: (name: String, id: String, onCreated: () -> Unit) -> Unit,
    onWipePersona: () -> Unit,
    onTestNotification: () -> Unit,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit
) {
    val prefs = state.preferences
    var newPersonaName by remember { mutableStateOf("") }
    var newPersonaId by remember { mutableStateOf("") }
    var showWipeConfirm by remember { mutableStateOf(false) }

    BackHandler(enabled = showWipeConfirm) { showWipeConfirm = false }

    Box(modifier = modifier.background(MaterialTheme.colorScheme.background)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("PREFERENCES", style = MaterialTheme.typography.labelSmall, color = AmberSpark)
                    Text("Settings & Copies", style = MaterialTheme.typography.headlineSmall)
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(AmberContainer)
                        .border(1.dp, AmberSpark.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                        .clickable { onTestNotification() }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Text("Test Nudge", style = MaterialTheme.typography.labelSmall, color = AmberSpark)
                }
            }

            if (!state.statusMessage.isNullOrBlank()) {
                BannerCard(text = state.statusMessage, isError = false, onDismiss = onDismissMessage)
            }
            if (!state.errorMessage.isNullOrBlank()) {
                BannerCard(text = state.errorMessage, isError = true, onDismiss = onDismissMessage)
            }

            // Notifications
            Surface(
                color = SlateSurface,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, SlateBorder, RoundedCornerShape(20.dp))
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        IconBadge(R.drawable.ic_notif_spark, tint = AmberSpark, bgColor = AmberContainer)
                        Text("Local Nudges", style = MaterialTheme.typography.titleMedium)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Occasional notifications", style = MaterialTheme.typography.bodyLarge)
                        Switch(
                            checked = prefs.notificationsEnabled,
                            onCheckedChange = { enabled -> onUpdatePrefs { it.copy(notificationsEnabled = enabled) } }
                        )
                    }
                    StepperRow(
                        label = "Nudges / day",
                        value = "${prefs.nudgesPerDay}",
                        onMinus = { onUpdatePrefs { it.copy(nudgesPerDay = (it.nudgesPerDay - 1).coerceAtLeast(1)) } },
                        onPlus = { onUpdatePrefs { it.copy(nudgesPerDay = (it.nudgesPerDay + 1).coerceAtMost(4)) } }
                    )
                    StepperRow(
                        label = "Start hour",
                        value = "${prefs.windowStartHour}:00",
                        onMinus = { onUpdatePrefs { it.copy(windowStartHour = (it.windowStartHour - 1).coerceAtLeast(0)) } },
                        onPlus = { onUpdatePrefs { it.copy(windowStartHour = (it.windowStartHour + 1).coerceAtMost(it.windowEndHour - 1)) } }
                    )
                    StepperRow(
                        label = "End hour",
                        value = "${prefs.windowEndHour}:00",
                        onMinus = { onUpdatePrefs { it.copy(windowEndHour = (it.windowEndHour - 1).coerceAtLeast(it.windowStartHour + 1)) } },
                        onPlus = { onUpdatePrefs { it.copy(windowEndHour = (it.windowEndHour + 1).coerceAtMost(23)) } }
                    )
                }
            }

            // Security
            Surface(
                color = SlateSurface,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, SlateBorder, RoundedCornerShape(20.dp))
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        IconBadge(R.drawable.ic_shield_lock, tint = IndigoGlow, bgColor = IndigoContainer)
                        Column {
                            Text("Vault Security", style = MaterialTheme.typography.titleMedium)
                            Text(state.securityLevel.label, style = MaterialTheme.typography.labelSmall, color = IndigoGlow)
                        }
                    }
                    if (hardwareBoundLock) {
                        Text(
                            text = "Hardware-bound CryptoObject lock is permanently enforced on Android 11+.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Require Biometric / PIN", style = MaterialTheme.typography.bodyLarge)
                            Switch(
                                checked = prefs.requireDeviceAuth,
                                onCheckedChange = { req -> onUpdatePrefs { it.copy(requireDeviceAuth = req) } }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Auto-lock grace", style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(0, 15, 60).forEach { sec ->
                                val picked = prefs.autoLockSeconds == sec
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (picked) AmberContainer else MaterialTheme.colorScheme.surfaceVariant)
                                        .border(1.dp, if (picked) AmberSpark else SlateBorder, RoundedCornerShape(10.dp))
                                        .clickable { onUpdatePrefs { it.copy(autoLockSeconds = sec) } }
                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        "${sec}s",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (picked) AmberSpark else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Create Copy / Persona
            Surface(
                color = SlateSurface,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, SlateBorder, RoundedCornerShape(20.dp))
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Multiple Copies (personaId)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Each copy gets its own hashed encrypted vault and HKDF subkey.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    PrivateTextField(
                        value = newPersonaName,
                        onValueChange = { newPersonaName = it },
                        placeholder = "Display name (e.g. Work Me)",
                        singleLine = true,
                        maxLength = 40
                    )
                    PrivateTextField(
                        value = newPersonaId,
                        onValueChange = { newPersonaId = it },
                        placeholder = "Optional slug (e.g. work-me)",
                        singleLine = true,
                        maxLength = 32
                    )
                    PrimaryActionButton(
                        text = "Create Isolated Copy",
                        onClick = {
                            if (newPersonaName.isNotBlank()) {
                                onCreatePersona(newPersonaName, newPersonaId) {
                                    newPersonaName = ""
                                    newPersonaId = ""
                                }
                            }
                        },
                        enabled = !state.isBusy,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            SecondaryActionButton(
                text = "Wipe Current Persona ('${state.activePersonaId}')",
                onClick = { showWipeConfirm = true },
                enabled = !state.isBusy,
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (showWipeConfirm) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f))
                    .clickable(enabled = true, onClick = { showWipeConfirm = false }),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    color = SlateSurface,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .padding(24.dp)
                        .fillMaxWidth()
                        .border(1.dp, CoralAlert, RoundedCornerShape(20.dp))
                        .clickable(enabled = true, onClick = {})
                ) {
                    Column(
                        modifier = Modifier.padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Wipe '${state.activePersonaId}'?", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Deletes all encrypted answers and DPO pairs for this copy on this phone. Other copies stay untouched.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            SecondaryActionButton(
                                text = "Cancel",
                                onClick = { showWipeConfirm = false },
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    showWipeConfirm = false
                                    onWipePersona()
                                },
                                enabled = !state.isBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Wipe", color = CoralAlert)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StepperRow(label: String, value: String, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { onMinus() }
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) { Text("−", style = MaterialTheme.typography.titleMedium) }
            Text(value, style = MaterialTheme.typography.labelLarge, color = AmberSpark)
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { onPlus() }
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) { Text("+", style = MaterialTheme.typography.titleMedium) }
        }
    }
}

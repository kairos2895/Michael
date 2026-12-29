package com.kairos.michael.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.kairos.michael.R
import com.kairos.michael.state.MichaelUiState
import com.kairos.michael.ui.components.PrimaryActionButton
import com.kairos.michael.ui.components.PrivateTextField
import com.kairos.michael.ui.theme.AmberSpark
import com.kairos.michael.ui.theme.IndigoContainer
import com.kairos.michael.ui.theme.IndigoGlow
import com.kairos.michael.ui.theme.SlateBorder
import com.kairos.michael.ui.theme.SlateSurface

@Composable
fun CloneScreen(
    modifier: Modifier = Modifier,
    state: MichaelUiState,
    onSaveAdapterMeta: (version: String, sha256: String) -> Unit,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit
) {
    val active = state.personas.firstOrNull { it.personaId == state.activePersonaId }

    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Illustrated Hero
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 142.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(SlateSurface)
                .border(1.dp, SlateBorder, RoundedCornerShape(22.dp))
        ) {
            Image(
                painter = painterResource(id = R.drawable.art_clone_orbs),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .matchParentSize()
                    .alpha(0.58f)
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(Color.Black.copy(alpha = 0.28f))
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("TWIN ENGINE", style = MaterialTheme.typography.labelSmall, color = AmberSpark)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(IndigoContainer.copy(alpha = 0.9f))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(state.activePersonaId, style = MaterialTheme.typography.labelSmall, color = IndigoGlow)
                    }
                }
                Column {
                    Text(active?.baseModel ?: "Qwen3-4B", style = MaterialTheme.typography.headlineLarge)
                    Text(
                        text = state.inferenceEngineLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Spec Pills
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SpecPill("Q4_K_M ~2.4 GB", Modifier.weight(1f))
            SpecPill("LoRA ~60 MB", Modifier.weight(1f))
            SpecPill("Offline Ready", Modifier.weight(1f))
        }

        if (!state.statusMessage.isNullOrBlank()) {
            BannerCard(text = state.statusMessage, isError = false, onDismiss = onDismissMessage)
        }
        if (!state.errorMessage.isNullOrBlank()) {
            BannerCard(text = state.errorMessage, isError = true, onDismiss = onDismissMessage)
        }

        key(active?.personaId, active?.adapterVersion, active?.adapterSha256) {
            var version by remember { mutableStateOf(active?.adapterVersion.orEmpty()) }
            var sha256 by remember { mutableStateOf(active?.adapterSha256.orEmpty()) }

            Surface(
                color = SlateSurface,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, SlateBorder, RoundedCornerShape(20.dp))
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(11.dp)
                ) {
                    Text("Pin Adapter Checksum", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Verify the Colab-exported .gguf SHA-256 before loading on phone or laptop. Encrypt adapters before storing in Drive.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    PrivateTextField(
                        value = version,
                        onValueChange = { version = it },
                        placeholder = "Version label (e.g. v1-2026-12)",
                        singleLine = true,
                        maxLength = 32
                    )
                    PrivateTextField(
                        value = sha256,
                        onValueChange = { sha256 = it },
                        placeholder = "64-char lowercase hex SHA-256",
                        minLines = 2,
                        maxLength = 64
                    )
                    PrimaryActionButton(
                        text = "Save Adapter Metadata",
                        onClick = { onSaveAdapterMeta(version, sha256) },
                        enabled = !state.isBusy,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
private fun SpecPill(label: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(SlateSurface)
            .border(1.dp, SlateBorder, RoundedCornerShape(12.dp))
            .padding(vertical = 10.dp, horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

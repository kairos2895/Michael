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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.kairos.michael.R
import com.kairos.michael.state.MichaelUiState
import com.kairos.michael.ui.components.PrimaryActionButton
import com.kairos.michael.ui.components.PrivateTextField
import com.kairos.michael.ui.components.SecondaryActionButton
import com.kairos.michael.ui.theme.AmberSpark
import com.kairos.michael.ui.theme.IndigoContainer
import com.kairos.michael.ui.theme.IndigoGlow
import com.kairos.michael.ui.theme.SlateBorder
import com.kairos.michael.ui.theme.SlateSurface

@Composable
fun DpoScreen(
    modifier: Modifier = Modifier,
    state: MichaelUiState,
    onSavePair: (prompt: String, candidateA: String, candidateB: String, chosen: String, rejected: String, onSaved: () -> Unit) -> Unit,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit
) {
    var promptText by remember { mutableStateOf("") }
    var replyA by remember { mutableStateOf("") }
    var replyB by remember { mutableStateOf("") }
    var myRewrite by remember { mutableStateOf("") }

    val clearForm = {
        promptText = ""
        replyA = ""
        replyB = ""
        myRewrite = ""
    }

    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Illustrated Header Banner
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 108.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(SlateSurface)
                .border(1.dp, SlateBorder, RoundedCornerShape(20.dp))
        ) {
            Image(
                painter = painterResource(id = R.drawable.art_clone_orbs),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .matchParentSize()
                    .alpha(0.45f)
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.28f))
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("DPO CALIBRATION", style = MaterialTheme.typography.labelSmall, color = AmberSpark)
                    Text("Spot the Impostor", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Pick which reply sounds like you",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(IndigoContainer.copy(alpha = 0.88f))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text("${state.dpoCount}", style = MaterialTheme.typography.titleMedium, color = IndigoGlow)
                }
            }
        }

        if (!state.statusMessage.isNullOrBlank()) {
            BannerCard(text = state.statusMessage, isError = false, onDismiss = onDismissMessage)
        }
        if (!state.errorMessage.isNullOrBlank()) {
            BannerCard(text = state.errorMessage, isError = true, onDismiss = onDismissMessage)
        }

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
                Text("Scenario", style = MaterialTheme.typography.labelLarge)
                PrivateTextField(
                    value = promptText,
                    onValueChange = { promptText = it },
                    placeholder = "Use a non-holdout prompt...",
                    minLines = 2,
                    maxLength = 600
                )

                Text("Reply A", style = MaterialTheme.typography.labelLarge, color = IndigoGlow)
                PrivateTextField(
                    value = replyA,
                    onValueChange = { replyA = it },
                    placeholder = "Candidate A...",
                    minLines = 3
                )

                Text("Reply B", style = MaterialTheme.typography.labelLarge, color = AmberSpark)
                PrivateTextField(
                    value = replyB,
                    onValueChange = { replyB = it },
                    placeholder = "Candidate B...",
                    minLines = 3
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SecondaryActionButton(
                        text = "Prefer A",
                        onClick = { onSavePair(promptText, replyA, replyB, replyA, replyB, clearForm) },
                        enabled = !state.isBusy,
                        modifier = Modifier.weight(1f)
                    )
                    PrimaryActionButton(
                        text = "Prefer B",
                        onClick = { onSavePair(promptText, replyA, replyB, replyB, replyA, clearForm) },
                        enabled = !state.isBusy,
                        modifier = Modifier.weight(1f)
                    )
                }

                Text("Or write your real reply", style = MaterialTheme.typography.labelLarge)
                PrivateTextField(
                    value = myRewrite,
                    onValueChange = { myRewrite = it },
                    placeholder = "Saves your words as chosen vs. A...",
                    minLines = 2
                )
                SecondaryActionButton(
                    text = "Save My Rewrite",
                    onClick = {
                        val rejected = replyA.ifBlank { replyB }
                        onSavePair(promptText, replyA, replyB, myRewrite, rejected, clearForm)
                    },
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

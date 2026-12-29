package com.kairos.michael.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kairos.michael.R
import com.kairos.michael.data.PersonalityPromptBank
import com.kairos.michael.state.MichaelUiState
import com.kairos.michael.ui.components.AnimatedTwinProgressRing
import com.kairos.michael.ui.components.AxisDotLegend
import com.kairos.michael.ui.components.IconBadge
import com.kairos.michael.ui.components.MirrorBrandEmblem
import com.kairos.michael.ui.components.MirrorHeroAtmosphere
import com.kairos.michael.ui.components.PersonalityRadarChart
import com.kairos.michael.ui.components.PrimaryActionButton
import com.kairos.michael.ui.components.SecondaryActionButton
import com.kairos.michael.ui.components.TactileCard
import com.kairos.michael.ui.theme.AmberContainer
import com.kairos.michael.ui.theme.AmberSpark
import com.kairos.michael.ui.theme.IndigoContainer
import com.kairos.michael.ui.theme.IndigoGlow
import com.kairos.michael.ui.theme.SageVerified
import com.kairos.michael.ui.theme.SlateBorder
import com.kairos.michael.ui.theme.SlateSurface

@Composable
fun HomeScreen(
    modifier: Modifier = Modifier,
    state: MichaelUiState,
    onStartOne: () -> Unit,
    onStartTen: () -> Unit,
    onOpenDpo: () -> Unit,
    onOpenClone: () -> Unit,
    onOpenExport: () -> Unit,
    onOpenSettings: () -> Unit,
    onSwitchPersona: (String) -> Unit,
    onLockNow: () -> Unit,
    onDismissMessage: () -> Unit
) {
    val activePersona = state.personas.firstOrNull { it.personaId == state.activePersonaId }
    val scroll = rememberScrollState()
    val totalPrompts = PersonalityPromptBank.allPrompts.size

    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(scroll)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Minimal editorial top header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f).padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MirrorBrandEmblem(size = 38.dp, animatePulse = true)
                Column {
                    Text(
                        text = activePersona?.displayName ?: "Michael",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${state.securityLevel.label}  •  Air-gapped",
                        style = MaterialTheme.typography.labelSmall,
                        color = IndigoGlow,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(SlateSurface)
                    .border(1.dp, SlateBorder, RoundedCornerShape(14.dp))
                    .clickable { onLockNow() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_lock),
                    contentDescription = "Lock Vault",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // Persona Switcher Strip
        if (state.personas.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                state.personas.forEach { persona ->
                    val selected = persona.personaId == state.activePersonaId
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(if (selected) AmberContainer else SlateSurface)
                            .border(
                                1.dp,
                                if (selected) AmberSpark else SlateBorder,
                                RoundedCornerShape(20.dp)
                            )
                            .clickable { onSwitchPersona(persona.personaId) }
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = persona.displayName,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) AmberSpark else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        if (!state.statusMessage.isNullOrBlank()) {
            BannerCard(text = state.statusMessage, isError = false, onDismiss = onDismissMessage)
        }
        if (!state.errorMessage.isNullOrBlank()) {
            BannerCard(text = state.errorMessage, isError = true, onDismiss = onDismissMessage)
        }

        // Atmospheric Mirror Hero Banner with Live Progress Ring
        MirrorHeroAtmosphere(height = 196.dp, backgroundRes = R.drawable.art_mirror_hero) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "DAILY REFLECTION",
                            style = MaterialTheme.typography.labelSmall,
                            color = AmberSpark
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = if (state.answerCount == 0) {
                                "Start shaping\nyour twin."
                            } else {
                                "Keep sharpening\nyour voice."
                            },
                            style = MaterialTheme.typography.headlineLarge,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                    }
                    AnimatedTwinProgressRing(
                        current = state.answerCount.coerceAtMost(totalPrompts),
                        target = totalPrompts,
                        size = 76.dp
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SecondaryActionButton(
                        text = "Answer 1",
                        onClick = onStartOne,
                        modifier = Modifier.weight(1f)
                    )
                    PrimaryActionButton(
                        text = "Quick 10",
                        onClick = onStartTen,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // Retrain Nudge Banner
        if (state.answersSinceExport >= 25) {
            TactileCard(
                onClick = onOpenExport,
                containerColor = AmberContainer.copy(alpha = 0.72f),
                borderColor = AmberSpark.copy(alpha = 0.6f)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    IconBadge(R.drawable.ic_spark, tint = AmberSpark, bgColor = AmberContainer)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${state.answersSinceExport} new answers ready",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "Export an encrypted bundle for Colab QLoRA.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Visual Stats Strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatTile("Answers", "${state.answerCount}", AmberSpark, Modifier.weight(1f))
            StatTile("DPO Pairs", "${state.dpoCount}", IndigoGlow, Modifier.weight(1f))
            StatTile("Holdout", "${state.holdoutCount}", SageVerified, Modifier.weight(1f))
        }

        // Personality Constellation Radar Card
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Trait Constellation", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "7 timeless axes — auto-balanced every deck",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                PersonalityRadarChart(axisCoverage = state.axisCoverage, size = 200.dp)
                AxisDotLegend(axisCoverage = state.axisCoverage)
            }
        }

        // Twin Art Quick Entry Card
        TactileCard(onClick = onOpenClone) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 104.dp)
                    .clip(RoundedCornerShape(18.dp))
            ) {
                Image(
                    painter = painterResource(id = R.drawable.art_clone_orbs),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .matchParentSize()
                        .alpha(0.55f)
                )
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(Color.Black.copy(alpha = 0.28f))
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("TWIN ENGINE", style = MaterialTheme.typography.labelSmall, color = AmberSpark)
                        Text("Qwen3-4B  •  LoRA", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            "One adapter fits phone & laptop",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconBadge(R.drawable.ic_nav_twin, tint = IndigoGlow, bgColor = IndigoContainer.copy(alpha = 0.88f))
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
    }
}

@Composable
private fun StatTile(label: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    Surface(
        color = SlateSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.border(1.dp, SlateBorder, RoundedCornerShape(16.dp))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = value,
                style = MaterialTheme.typography.headlineSmall,
                color = accent
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun BannerCard(text: String, isError: Boolean, onDismiss: () -> Unit) {
    val bg = if (isError) MaterialTheme.colorScheme.error.copy(alpha = 0.14f)
    else MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f)
    val fg = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary

    Surface(
        color = bg,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, fg.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
            .clickable { onDismiss() }
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = fg,
            modifier = Modifier.padding(13.dp)
        )
    }
}

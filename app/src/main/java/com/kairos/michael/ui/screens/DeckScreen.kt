package com.kairos.michael.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kairos.michael.R
import com.kairos.michael.data.InputValidator
import com.kairos.michael.model.PromptFormat
import com.kairos.michael.model.PromptItem
import com.kairos.michael.state.MichaelUiState
import com.kairos.michael.ui.components.MirrorBrandEmblem
import com.kairos.michael.ui.components.PrimaryActionButton
import com.kairos.michael.ui.components.PrivateTextField
import com.kairos.michael.ui.components.SecondaryActionButton
import com.kairos.michael.ui.theme.AmberContainer
import com.kairos.michael.ui.theme.AmberSpark
import com.kairos.michael.ui.theme.IndigoContainer
import com.kairos.michael.ui.theme.IndigoGlow
import com.kairos.michael.ui.theme.SlateBorder
import com.kairos.michael.ui.theme.SlateElevated
import com.kairos.michael.ui.theme.SlateSurface

private sealed interface DeckCardSlot {
    data class FollowUp(val recordId: String, val question: String) : DeckCardSlot
    data class Prompt(val item: PromptItem, val isLast: Boolean) : DeckCardSlot
}

@Composable
fun DeckScreen(
    modifier: Modifier = Modifier,
    state: MichaelUiState,
    onSubmit: (PromptItem, String, List<String>, Int) -> Unit,
    onSubmitFollowUp: (String) -> Unit,
    onSkipFollowUp: () -> Unit,
    onSkipPrompt: () -> Unit,
    onVoiceInput: ((String) -> Unit) -> Unit,
    onDismissMessage: () -> Unit,
    onBack: () -> Unit,
    onRunAnotherTen: () -> Unit
) {
    val deck = state.activeDeck
    val scroll = rememberScrollState()
    var pendingVoiceWarningCb by remember { mutableStateOf<((String) -> Unit)?>(null) }

    BackHandler(enabled = pendingVoiceWarningCb != null) { pendingVoiceWarningCb = null }

    Box(modifier = modifier.background(MaterialTheme.colorScheme.background)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Focused sanctuary top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(SlateSurface)
                        .border(1.dp, SlateBorder, RoundedCornerShape(14.dp))
                        .clickable { onBack() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_back),
                        contentDescription = "Back",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }

                if (deck != null && !deck.completed) {
                    Text(
                        text = "${(deck.currentIndex + 1).coerceAtMost(deck.prompts.size)} of ${deck.prompts.size}",
                        style = MaterialTheme.typography.labelLarge,
                        color = AmberSpark
                    )
                }

                if (deck != null && !deck.completed && deck.followUpPrompt == null) {
                    TextButton(onClick = onSkipPrompt, enabled = !state.isBusy) {
                        Text("Skip", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    Spacer(modifier = Modifier.width(48.dp))
                }
            }

            if (deck == null || deck.completed) {
                Surface(
                    color = SlateSurface,
                    shape = RoundedCornerShape(22.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, SlateBorder, RoundedCornerShape(22.dp))
                ) {
                    Column(
                        modifier = Modifier.padding(28.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        MirrorBrandEmblem(size = 78.dp, animatePulse = true)
                        Text(
                            text = "Captured quietly.",
                            style = MaterialTheme.typography.headlineLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "${deck?.answeredInSession ?: 0} new reflection(s) encrypted in your vault. Total: ${state.answerCount}.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            SecondaryActionButton(
                                text = "Home",
                                onClick = onBack,
                                modifier = Modifier.weight(1f)
                            )
                            PrimaryActionButton(
                                text = "Run 10 more",
                                onClick = onRunAnotherTen,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
                return@Column
            }

            // Animated Pill Dots Progress Indicator
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                repeat(deck.prompts.size) { i ->
                    val active = i == deck.currentIndex
                    val done = i < deck.currentIndex
                    val pillColor by animateColorAsState(
                        targetValue = when {
                            done -> AmberSpark
                            active -> IndigoGlow
                            else -> SlateBorder
                        },
                        animationSpec = tween(260),
                        label = "dotColor"
                    )
                    val dotHeight by animateDpAsState(
                        targetValue = if (active) 7.dp else 5.dp,
                        animationSpec = tween(220),
                        label = "dotHeight"
                    )
                    Box(
                        modifier = Modifier
                            .weight(if (active) 2f else 1f)
                            .height(dotHeight)
                            .clip(CircleShape)
                            .background(pillColor)
                    )
                }
            }

            if (!state.errorMessage.isNullOrBlank()) {
                BannerCard(text = state.errorMessage, isError = true, onDismiss = onDismissMessage)
            }

            // Smooth immutable-slot AnimatedContent so exiting cards never swap to new content.
            val currentSlot: DeckCardSlot = if (deck.followUpPrompt != null) {
                DeckCardSlot.FollowUp(deck.lastSavedRecordId.orEmpty(), deck.followUpPrompt)
            } else {
                val safeIdx = deck.currentIndex.coerceIn(0, (deck.prompts.size - 1).coerceAtLeast(0))
                DeckCardSlot.Prompt(
                    item = deck.prompts[safeIdx],
                    isLast = safeIdx + 1 == deck.prompts.size
                )
            }

            LaunchedEffect(currentSlot) {
                scroll.scrollTo(0)
            }

            AnimatedContent(
                targetState = currentSlot,
                transitionSpec = {
                    (slideInHorizontally(animationSpec = tween(320, easing = FastOutSlowInEasing)) { it / 4 } +
                        fadeIn(tween(260))) togetherWith
                        (slideOutHorizontally(animationSpec = tween(240)) { -it / 5 } + fadeOut(tween(180)))
                },
                label = "deckCardTransition"
            ) { slot ->
                if (slot is DeckCardSlot.FollowUp) {
                    key(slot.recordId) {
                        var followUpText by remember { mutableStateOf("") }
                        Surface(
                            color = SlateSurface,
                            shape = RoundedCornerShape(22.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, IndigoGlow.copy(alpha = 0.65f), RoundedCornerShape(22.dp))
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Text(
                                    text = "QUICK FOLLOW-UP  •  OPTIONAL",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = IndigoGlow
                                )
                                Text(
                                    text = slot.question,
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                PrivateTextField(
                                    value = followUpText,
                                    onValueChange = { followUpText = it },
                                    placeholder = "One honest sentence...",
                                    minLines = 3
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    SecondaryActionButton(
                                        text = "Skip",
                                        onClick = onSkipFollowUp,
                                        enabled = !state.isBusy,
                                        modifier = Modifier.weight(1f)
                                    )
                                    PrimaryActionButton(
                                        text = "Save & Next",
                                        onClick = { onSubmitFollowUp(followUpText) },
                                        enabled = !state.isBusy,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }
                } else if (slot is DeckCardSlot.Prompt) {
                    val prompt = slot.item
                    key(prompt.id) {
                        var answerText by remember { mutableStateOf("") }
                        var selected by remember { mutableStateOf(listOf<String>()) }
                        var confidence by remember { mutableIntStateOf(4) }

                        Surface(
                            color = SlateSurface,
                            shape = RoundedCornerShape(22.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, SlateBorder, RoundedCornerShape(22.dp))
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(15.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(IndigoContainer)
                                            .padding(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            text = prompt.axis.label,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = IndigoGlow
                                        )
                                    }
                                    Text(
                                        text = "#${prompt.contextTag}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                Text(
                                    text = prompt.question,
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )

                                if (prompt.options.isNotEmpty()) {
                                    val maxSelect = if (prompt.format == PromptFormat.RANKING) 2 else 1
                                    Text(
                                        text = if (maxSelect == 2) "Pick up to 2" else "Tap your honest reflex",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        prompt.options.forEach { option ->
                                            val isSelected = option in selected
                                            val optBg by animateColorAsState(
                                                targetValue = if (isSelected) AmberContainer else SlateElevated,
                                                animationSpec = tween(180),
                                                label = "optBg"
                                            )
                                            val optBorder by animateColorAsState(
                                                targetValue = if (isSelected) AmberSpark else SlateBorder,
                                                animationSpec = tween(180),
                                                label = "optBorder"
                                            )
                                            val optText by animateColorAsState(
                                                targetValue = if (isSelected) AmberSpark else MaterialTheme.colorScheme.onSurface,
                                                animationSpec = tween(180),
                                                label = "optText"
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(14.dp))
                                                    .background(optBg)
                                                    .border(1.dp, optBorder, RoundedCornerShape(14.dp))
                                                    .clickable {
                                                        selected = if (maxSelect == 1) {
                                                            if (isSelected) emptyList() else listOf(option)
                                                        } else {
                                                            when {
                                                                isSelected -> selected - option
                                                                selected.size < maxSelect -> selected + option
                                                                else -> selected.drop(1) + option
                                                            }
                                                        }
                                                    }
                                                    .padding(horizontal = 14.dp, vertical = 13.dp)
                                            ) {
                                                Text(
                                                    text = option,
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    color = optText
                                                )
                                            }
                                        }
                                    }
                                }

                                PrivateTextField(
                                    value = answerText,
                                    onValueChange = { answerText = it },
                                    placeholder = if (prompt.options.isEmpty()) {
                                        "Write how you'd actually respond..."
                                    } else {
                                        "Optional nuance in your own words..."
                                    },
                                    minLines = if (prompt.options.isEmpty()) 4 else 2
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(IndigoContainer.copy(alpha = 0.6f))
                                            .clickable {
                                                pendingVoiceWarningCb = { spoken ->
                                                    val combined = if (answerText.isBlank()) spoken else "$answerText $spoken"
                                                    answerText = combined.take(InputValidator.MAX_ANSWER_LEN)
                                                }
                                            }
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Icon(
                                            painter = painterResource(id = R.drawable.ic_mic),
                                            contentDescription = "Voice input",
                                            tint = IndigoGlow,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Text(
                                            text = "Voice",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = IndigoGlow
                                        )
                                    }
                                    Text(
                                        text = "${answerText.length}/${InputValidator.MAX_ANSWER_LEN}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                // Confidence selector
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = "How strongly is this 'me'? ($confidence/5)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        (1..5).forEach { lvl ->
                                            val picked = confidence == lvl
                                            val pillBg by animateColorAsState(
                                                if (picked) AmberContainer else SlateElevated,
                                                animationSpec = tween(160),
                                                label = "confBg"
                                            )
                                            val pillBorder by animateColorAsState(
                                                if (picked) AmberSpark else SlateBorder,
                                                animationSpec = tween(160),
                                                label = "confBorder"
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(pillBg)
                                                    .border(1.dp, pillBorder, RoundedCornerShape(10.dp))
                                                    .clickable { confidence = lvl }
                                                    .padding(vertical = 8.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = "$lvl",
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = if (picked) AmberSpark else MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }

                                PrimaryActionButton(
                                    text = if (slot.isLast) "Save & Finish" else "Save & Next",
                                    onClick = { onSubmit(prompt, answerText, selected, confidence) },
                                    enabled = !state.isBusy,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }
        }

        // In-window privacy warning modal (inherits FLAG_SECURE & HIDE_OVERLAY_WINDOWS)
        val cb = pendingVoiceWarningCb
        if (cb != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.68f))
                    .clickable(enabled = true, onClick = { pendingVoiceWarningCb = null }),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    color = SlateSurface,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .padding(24.dp)
                        .fillMaxWidth()
                        .border(1.dp, AmberSpark.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
                        .clickable(enabled = true, onClick = {})
                ) {
                    Column(
                        modifier = Modifier.padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Voice Input Notice", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Android's speech recognizer runs outside Michael and may use your device's default speech provider. Type instead for strict offline privacy.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            SecondaryActionButton(
                                text = "Cancel",
                                onClick = { pendingVoiceWarningCb = null },
                                modifier = Modifier.weight(1f)
                            )
                            PrimaryActionButton(
                                text = "Use Voice",
                                onClick = {
                                    pendingVoiceWarningCb = null
                                    onVoiceInput(cb)
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
}

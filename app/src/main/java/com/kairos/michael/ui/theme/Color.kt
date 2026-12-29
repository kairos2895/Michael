package com.kairos.michael.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * "Nocturne Mirror" — Analogous-based Split-Complementary dark palette (60-30-10 rule):
 * - 60% Deep Obsidian-Slate canvas/surfaces (avoids pure #000000 halation on OLED)
 * - 30% Soft Periwinkle / Indigo structural tones (calm, private, trustworthy)
 * - 10% Warm Amber-Gold primary accent (human voice, reflection spark, clear CTAs)
 *
 * Verified contrast ratios:
 * - TextPrimary (#F2F0EC) on Surface (#191C28)  ≈ 14.5:1 (WCAG AAA)
 * - TextSecondary (#B2B8C9) on Surface (#191C28) ≈ 8.3:1 (WCAG AAA)
 * - TextMuted (#8A92A8) on Surface (#191C28)    ≈ 5.3:1 (WCAG AA)
 * - OnAmber (#16120B) on Amber (#F2B463)        ≈ 10.2:1 (WCAG AAA)
 */
val ObsidianCanvas = Color(0xFF11131B)
val SlateSurface = Color(0xFF191C28)
val SlateElevated = Color(0xFF222637)
val SlateBorder = Color(0xFF30364C)

val IndigoGlow = Color(0xFF8E9BF5)
val IndigoContainer = Color(0xFF252A4A)

val AmberSpark = Color(0xFFF2B463)
val AmberContainer = Color(0xFF3A2D1A)
val OnAmber = Color(0xFF16120B)

val SageVerified = Color(0xFF7CD4A8)
val CoralAlert = Color(0xFFF28482)

val IvoryText = Color(0xFFF2F0EC)
val MistText = Color(0xFFB2B8C9)
val SlateTextMuted = Color(0xFF8A92A8)

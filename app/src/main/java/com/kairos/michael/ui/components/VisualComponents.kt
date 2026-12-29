package com.kairos.michael.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.foundation.Image
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kairos.michael.R
import com.kairos.michael.model.PersonalityAxis
import com.kairos.michael.state.AppScreen
import com.kairos.michael.ui.theme.AmberSpark
import com.kairos.michael.ui.theme.IndigoContainer
import com.kairos.michael.ui.theme.IndigoGlow
import com.kairos.michael.ui.theme.IvoryText
import com.kairos.michael.ui.theme.ObsidianCanvas
import com.kairos.michael.ui.theme.SlateBorder
import com.kairos.michael.ui.theme.SlateSurface
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Animated bespoke "Mirrored Twin Spark" brand mark rendered crisply via Canvas.
 * Gently breathes to feel alive, calm, and introspective.
 */
@Composable
fun MirrorBrandEmblem(
    size: Dp = 88.dp,
    animatePulse: Boolean = true,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "mirrorPulse")
    val pulse by transition.animateFloat(
        initialValue = 0.88f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )
    val glowAlpha by transition.animateFloat(
        initialValue = 0.16f,
        targetValue = 0.36f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "glowAlpha"
    )
    val activePulse = if (animatePulse) pulse else 1f
    val activeGlow = if (animatePulse) glowAlpha else 0.22f

    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val s = minOf(w, h) / 108f

        // Soft ambient radial glow behind the spark
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(AmberSpark.copy(alpha = activeGlow), Color.Transparent),
                center = Offset(54f * s, 40f * s),
                radius = 44f * s * activePulse
            ),
            center = Offset(54f * s, 40f * s),
            radius = 44f * s * activePulse
        )

        // Subtle outer mirror ring
        drawCircle(
            color = IndigoGlow.copy(alpha = 0.18f),
            center = Offset(54f * s, 54f * s),
            radius = 44f * s,
            style = Stroke(width = 1.2f * s)
        )

        // Left reflection arch (soft periwinkle)
        val leftPath = Path().apply {
            moveTo(31f * s, 70f * s)
            cubicTo(31f * s, 45f * s, 43f * s, 35f * s, 54f * s, 49f * s)
            cubicTo(47f * s, 55f * s, 44f * s, 62f * s, 44f * s, 70f * s)
        }
        drawPath(
            path = leftPath,
            color = IndigoGlow,
            style = Stroke(width = 4.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )

        // Right mirrored arch (warm ivory)
        val rightPath = Path().apply {
            moveTo(77f * s, 70f * s)
            cubicTo(77f * s, 45f * s, 65f * s, 35f * s, 54f * s, 49f * s)
            cubicTo(61f * s, 55f * s, 64f * s, 62f * s, 64f * s, 70f * s)
        }
        drawPath(
            path = rightPath,
            color = IvoryText,
            style = Stroke(width = 4.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )

        // Horizon mirror reflection line
        drawLine(
            color = IndigoGlow.copy(alpha = 0.42f),
            start = Offset(34f * s, 75f * s),
            end = Offset(74f * s, 75f * s),
            strokeWidth = 1.8f * s,
            cap = StrokeCap.Round
        )

        // Warm amber spark
        val sparkScale = if (animatePulse) (0.94f + (pulse - 0.88f) * 0.6f) else 1f
        val cx = 54f * s
        val cy = 37f * s
        val rOut = 10f * s * sparkScale
        val rIn = 3.2f * s * sparkScale
        val spark = Path().apply {
            moveTo(cx, cy - rOut)
            lineTo(cx + rIn, cy - rIn)
            lineTo(cx + rOut, cy)
            lineTo(cx + rIn, cy + rIn)
            lineTo(cx, cy + rOut)
            lineTo(cx - rIn, cy + rIn)
            lineTo(cx - rOut, cy)
            lineTo(cx - rIn, cy - rIn)
            close()
        }
        drawPath(path = spark, color = AmberSpark)
    }
}

/**
 * Animated atmospheric hero card with calm drifting mirror ripples rendered natively via Canvas
 * (zero network, silky 60-120fps on iQOO Neo 10R).
 */
@Composable
fun MirrorHeroAtmosphere(
    modifier: Modifier = Modifier,
    height: Dp = 196.dp,
    @DrawableRes backgroundRes: Int? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val infinite = rememberInfiniteTransition(label = "heroDrift")
    val drift by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 12000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wavePhase"
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = height)
            .clip(RoundedCornerShape(22.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF1F243D), Color(0xFF151824), Color(0xFF221C18))
                )
            )
            .border(1.dp, SlateBorder, RoundedCornerShape(22.dp))
    ) {
        if (backgroundRes != null) {
            Image(
                painter = painterResource(id = backgroundRes),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .matchParentSize()
                    .alpha(0.38f)
            )
        }
        Canvas(modifier = Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val sunX = w * 0.80f + sin(drift) * 14f
            val sunY = h * 0.36f + cos(drift) * 8f

            // Warm amber horizon glow
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(AmberSpark.copy(alpha = 0.28f), Color.Transparent),
                    center = Offset(sunX, sunY),
                    radius = h * 0.95f
                ),
                center = Offset(sunX, sunY),
                radius = h * 0.95f
            )

            // Calm indigo secondary mist
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(IndigoGlow.copy(alpha = 0.18f), Color.Transparent),
                    center = Offset(w * 0.18f, h * 0.2f),
                    radius = h * 1.1f
                ),
                center = Offset(w * 0.18f, h * 0.2f),
                radius = h * 1.1f
            )

            // Mirror horizon ripples
            for (i in 0..2) {
                val yBase = h * (0.68f + i * 0.11f)
                val alpha = 0.16f - i * 0.04f
                val wave = Path().apply {
                    moveTo(0f, yBase)
                    val step = w / 4f
                    for (k in 0..3) {
                        val x1 = k * step + step * 0.5f
                        val x2 = (k + 1) * step
                        val amp = sin(drift + k * 1.3f + i) * (5f + i * 2f)
                        quadraticTo(x1, yBase + amp, x2, yBase)
                    }
                }
                drawPath(
                    path = wave,
                    color = (if (i == 0) AmberSpark else IndigoGlow).copy(alpha = alpha),
                    style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }
        Box(modifier = Modifier.fillMaxWidth().padding(20.dp), content = content)
    }
}

/**
 * Animated 7-axis Personality Constellation Radar Chart — replaces walls of flat bars with
 * an interactive-feeling visual snapshot of your digital twin's growth.
 */
@Composable
fun PersonalityRadarChart(
    axisCoverage: Map<PersonalityAxis, Int>,
    maxPerAxis: Float = 16f,
    size: Dp = 220.dp,
    modifier: Modifier = Modifier
) {
    val axes = PersonalityAxis.entries
    val animatedValues = axes.map { axis ->
        val raw = ((axisCoverage[axis] ?: 0) / maxPerAxis).coerceIn(0.06f, 1f)
        animateFloatAsState(
            targetValue = raw,
            animationSpec = spring(dampingRatio = 0.72f, stiffness = 200f),
            label = "radar_${axis.id}"
        ).value
    }

    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(size)) {
            val center = Offset(this.size.width / 2f, this.size.height / 2f)
            val radius = minOf(this.size.width, this.size.height) * 0.39f
            val n = axes.size

            // Concentric heptagon grid rings
            listOf(0.33f, 0.66f, 1f).forEach { ring ->
                val ringPath = Path()
                for (i in 0 until n) {
                    val angle = (2.0 * PI * i / n) - PI / 2.0
                    val x = center.x + (radius * ring * cos(angle)).toFloat()
                    val y = center.y + (radius * ring * sin(angle)).toFloat()
                    if (i == 0) ringPath.moveTo(x, y) else ringPath.lineTo(x, y)
                }
                ringPath.close()
                drawPath(
                    path = ringPath,
                    color = SlateBorder.copy(alpha = if (ring == 1f) 0.9f else 0.5f),
                    style = Stroke(width = 1.2f)
                )
            }

            // Spokes
            for (i in 0 until n) {
                val angle = (2.0 * PI * i / n) - PI / 2.0
                val x = center.x + (radius * cos(angle)).toFloat()
                val y = center.y + (radius * sin(angle)).toFloat()
                drawLine(
                    color = SlateBorder.copy(alpha = 0.55f),
                    start = center,
                    end = Offset(x, y),
                    strokeWidth = 1f
                )
            }

            // Filled personality polygon
            val dataPath = Path()
            val points = mutableListOf<Offset>()
            for (i in 0 until n) {
                val angle = (2.0 * PI * i / n) - PI / 2.0
                val r = radius * animatedValues[i]
                val pt = Offset(
                    center.x + (r * cos(angle)).toFloat(),
                    center.y + (r * sin(angle)).toFloat()
                )
                points.add(pt)
                if (i == 0) dataPath.moveTo(pt.x, pt.y) else dataPath.lineTo(pt.x, pt.y)
            }
            dataPath.close()

            drawPath(
                path = dataPath,
                brush = Brush.radialGradient(
                    colors = listOf(AmberSpark.copy(alpha = 0.36f), IndigoGlow.copy(alpha = 0.22f)),
                    center = center,
                    radius = radius
                )
            )
            drawPath(
                path = dataPath,
                color = AmberSpark.copy(alpha = 0.9f),
                style = Stroke(width = 2.4f, join = StrokeJoin.Round)
            )

            // Glowing axis vertices
            points.forEachIndexed { idx, pt ->
                val count = axisCoverage[axes[idx]] ?: 0
                val dotColor = if (count > 0) AmberSpark else IndigoGlow.copy(alpha = 0.55f)
                drawCircle(color = ObsidianCanvas, radius = 6.5f, center = pt)
                drawCircle(color = dotColor, radius = 4.5f, center = pt)
            }
        }
    }
}

/**
 * Animated circular completion ring (great for Home hero or deck milestone).
 */
@Composable
fun AnimatedTwinProgressRing(
    current: Int,
    target: Int = 120,
    size: Dp = 74.dp,
    modifier: Modifier = Modifier
) {
    val pct = (current.toFloat() / target.coerceAtLeast(1)).coerceIn(0f, 1f)
    val sweep by animateFloatAsState(
        targetValue = pct * 360f,
        animationSpec = tween(durationMillis = 750, easing = FastOutSlowInEasing),
        label = "ringSweep"
    )
    Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(size)) {
            val stroke = 6.dp.toPx()
            val inset = stroke / 2f
            val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
            drawArc(
                color = IndigoContainer,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
            drawArc(
                brush = Brush.sweepGradient(listOf(IndigoGlow, AmberSpark, IndigoGlow)),
                startAngle = -90f,
                sweepAngle = if (sweep < 2f && current > 0) 6f else sweep,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "${(pct * 100).toInt()}%",
                style = MaterialTheme.typography.titleMedium,
                color = IvoryText
            )
            Text(
                text = "$current/$target",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Tactile spring-scaled pressable card (makes UI feel physical, like a real polished app).
 */
@Composable
fun TactileCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = SlateSurface,
    borderColor: Color = SlateBorder,
    content: @Composable () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = 500f),
        label = "cardPress"
    )
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(18.dp),
        modifier = modifier
            .scale(scale)
            .border(1.dp, borderColor, RoundedCornerShape(18.dp))
            .clip(RoundedCornerShape(18.dp))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
    ) {
        content()
    }
}

/**
 * Sleek bottom navigation bar unifying Home, DPO, Twin, Sync, and Settings into real app chrome.
 */
@Composable
fun MichaelBottomBar(
    activeScreen: AppScreen,
    onNavigate: (AppScreen) -> Unit,
    modifier: Modifier = Modifier
) {
    val items = listOf(
        Triple(AppScreen.HOME, "Home", R.drawable.ic_nav_home),
        Triple(AppScreen.DPO, "Calibrate", R.drawable.ic_scale),
        Triple(AppScreen.CLONE, "Twin", R.drawable.ic_nav_twin),
        Triple(AppScreen.EXPORT_IMPORT, "Sync", R.drawable.ic_sync),
        Triple(AppScreen.SETTINGS, "Copies", R.drawable.ic_settings)
    )

    Surface(
        color = SlateSurface,
        tonalElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .border(width = 1.dp, color = SlateBorder, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
            .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEach { (screen, label, iconRes) ->
                val selected = activeScreen == screen
                val tint by animateColorAsState(
                    targetValue = if (selected) AmberSpark else MaterialTheme.colorScheme.onSurfaceVariant,
                    animationSpec = tween(220),
                    label = "navTint"
                )
                val pillBg by animateColorAsState(
                    targetValue = if (selected) AmberSpark.copy(alpha = 0.14f) else Color.Transparent,
                    animationSpec = tween(220),
                    label = "navPill"
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(pillBg)
                        .clickable { onNavigate(screen) }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        painter = painterResource(id = iconRes),
                        contentDescription = label,
                        tint = tint,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = tint,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

@Composable
fun IconBadge(
    @DrawableRes iconRes: Int,
    tint: Color = IndigoGlow,
    bgColor: Color = IndigoContainer,
    size: Dp = 38.dp
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(bgColor),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(id = iconRes),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(size * 0.52f)
        )
    }
}

@Composable
fun AxisDotLegend(axisCoverage: Map<PersonalityAxis, Int>, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PersonalityAxis.entries.chunked(2).forEach { pair ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                pair.forEach { axis ->
                    val count = axisCoverage[axis] ?: 0
                    val done = count >= 16
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (done) MaterialTheme.colorScheme.tertiary else if (count > 0) AmberSpark else IndigoGlow.copy(alpha = 0.45f))
                            )
                            Text(
                                text = axis.label.substringBefore(" "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            text = "$count",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

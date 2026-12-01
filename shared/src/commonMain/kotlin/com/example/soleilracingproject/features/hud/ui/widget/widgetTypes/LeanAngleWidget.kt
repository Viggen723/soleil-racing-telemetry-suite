package com.example.soleilracingproject.features.hud.ui.widget.widgetTypes

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.soleilracingproject.model.telemetry.TelemetryPoint
import com.example.soleilracingproject.util.tools.ConversionTools
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.roundToInt

private val SoleilRed = Color(0xFFD71344)
private val LeanCyan = Color(0xFF00E5FF)
private val GaugeOrange = Color(0xFFFF8F00)

private const val MAX_LEAN_DEGREES = 60f

fun calculateLeanAngleDegrees(point: TelemetryPoint?): Float {
    if (point == null) return 0f
    val qw = point.qw
    val qi = point.qi
    val qj = point.qj
    val qk = point.qk

    if (qi != 0f || qj != 0f || qk != 0f) {
        val euler = ConversionTools.quaternionToEuler(
            x = qi.toDouble(),
            y = qj.toDouble(),
            z = qk.toDouble(),
            w = qw.toDouble()
        )
        return euler.roll.toFloat()
    }

    // Fallback: estimate lean angle from lateral acceleration (accelY in Gs)
    val rollRad = atan2(point.accelY, 1f)
    return (rollRad * 180f / PI.toFloat())
}

@Composable
fun LeanAngleWidget(telemetry: TelemetryPoint?) {
    val rawAngle = calculateLeanAngleDegrees(telemetry)

    // Smooth transition between lean angles
    val leanAngle by animateFloatAsState(
        targetValue = rawAngle,
        animationSpec = tween(durationMillis = 150),
        label = "LeanAngleAnimation"
    )

    val trackColor = MaterialTheme.colorScheme.outlineVariant
    val absAngle = abs(leanAngle)
    val roundedAngle = absAngle.roundToInt()

    val displayText = if (absAngle >= 60f) "60°+" else "$roundedAngle°"
    val clampedLeanAngle = leanAngle.coerceIn(-MAX_LEAN_DEGREES, MAX_LEAN_DEGREES)

    val directionLabel = when {
        rawAngle < -2f -> "LEFT"
        rawAngle > 2f -> "RIGHT"
        else -> "UPRIGHT"
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().padding(8.dp),
        contentAlignment = Alignment.Center
    ) {
        val numberSize = (min(maxWidth.value, maxHeight.value) * 0.22f).sp

        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokeWidth = size.minDimension * 0.08f
            val diameter = size.minDimension - strokeWidth
            val topLeft = Offset((size.width - diameter) / 2, (size.height - diameter) / 2)
            val arcSize = Size(diameter, diameter)
            val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round)

            // Soleil Crest Arch track (210° to 330° = 120° top arch, like a 6th of a circle)
            drawArc(
                color = trackColor,
                startAngle = 210f,
                sweepAngle = 120f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = stroke
            )

            // Top middle line (0° mark at 270°)
            val centerAngleRad = (270f * PI / 180.0).toFloat()
            val radius = diameter / 2f
            val centerPt = center
            val lineStart = Offset(
                centerPt.x + (radius - strokeWidth) * kotlin.math.cos(centerAngleRad),
                centerPt.y + (radius - strokeWidth) * kotlin.math.sin(centerAngleRad)
            )
            val lineEnd = Offset(
                centerPt.x + (radius + strokeWidth) * kotlin.math.cos(centerAngleRad),
                centerPt.y + (radius + strokeWidth) * kotlin.math.sin(centerAngleRad)
            )
            drawLine(
                color = Color.White.copy(alpha = 0.8f),
                start = lineStart,
                end = lineEnd,
                strokeWidth = 4f
            )

            // Active Lean Arc extending out from 0° (top middle, 270°)
            // Sweep range is 60° on each side (270° down to 210° left, or 270° up to 330° right)
            val maxSweepPerSide = 60f
            val activeSweep = (clampedLeanAngle / MAX_LEAN_DEGREES) * maxSweepPerSide

            if (abs(activeSweep) > 0.5f) {
                val activeColor = when {
                    absAngle > 45f -> SoleilRed
                    absAngle > 25f -> GaugeOrange
                    else -> LeanCyan
                }

                drawArc(
                    color = activeColor,
                    startAngle = 270f, // Starts at 0° (top middle)
                    sweepAngle = activeSweep, // Negative = sweeps left, Positive = sweeps right
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = stroke
                )
            }
        }

        // Center Text
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "LEAN ANGLE",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline
            )
            Text(
                text = displayText,
                style = MaterialTheme.typography.displayLarge.copy(
                    fontSize = numberSize,
                    lineHeight = numberSize * 1.1f,
                    fontWeight = FontWeight.Bold
                ),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = directionLabel,
                style = MaterialTheme.typography.labelMedium,
                color = if (directionLabel == "UPRIGHT") MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

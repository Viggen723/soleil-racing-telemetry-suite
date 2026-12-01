package com.example.soleilracingproject.features.hud.ui.widget.widgetTypes

import com.example.soleilracingproject.model.settings.SpeedUnit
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
import com.example.soleilracingproject.util.tools.ConversionTools.formatOneDecimal
import kotlin.math.min

private val SoleilRed = Color(0xFFD71344)
private val GaugeOrange = Color(0xFFFF8F00)

@Composable
fun SpeedometerWidget(telemetry: TelemetryPoint?, maxSpeed: Float = 180f, speedUnit: SpeedUnit = SpeedUnit.MPH) {
    val speed = telemetry?.speed ?: 0f

    val fraction by animateFloatAsState(
        targetValue = (speed / maxSpeed).coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 150),
        label = "SpeedometerFraction"
    )

    val trackColor = MaterialTheme.colorScheme.outlineVariant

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

            // Soleil Crest Arch (210° to 330° = 120° top arc, like a 6th of a circle)
            drawArc(
                color = trackColor,
                startAngle = 210f,
                sweepAngle = 120f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = stroke
            )

            if (fraction > 0f) {
                val activeColor = if (fraction > 0.75f) SoleilRed else GaugeOrange
                drawArc(
                    color = activeColor,
                    startAngle = 210f,
                    sweepAngle = 120f * fraction,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = stroke
                )
            }
        }

        // The text in the middle of the gauge
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "SPEED",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline
            )
            Text(
                text = speedUnit.fromMph(speed).formatOneDecimal(),
                style = MaterialTheme.typography.displayLarge.copy(
                    fontSize = numberSize,
                    lineHeight = numberSize * 1.1f,
                    fontWeight = FontWeight.Bold
                ),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = speedUnit.label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.outline
            )
        }
    }
}

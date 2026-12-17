package com.vtlo.unrestrict3d

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

private val PANELS = listOf(R.drawable.panel_left, R.drawable.panel_mid, R.drawable.panel_right)
private val DESAT = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0.15f) })

/**
 * Same layout as the repo banner: three panels side by side (surface, drawing, robots) with thin
 * dark seams, a slow pan on each, CRT scan-lines, a sweeping light line, and a fade into the
 * screen background at the bottom so the title sits on it.
 */
@Composable
fun AnimatedBanner(modifier: Modifier = Modifier, scrimTo: Color = Color(0xFF0E0E10)) {
    val t = rememberInfiniteTransition(label = "banner")
    val pan by t.animateFloat(-1f, 1f, infiniteRepeatable(tween(11000, easing = LinearEasing), RepeatMode.Reverse), label = "pan")
    val sweep by t.animateFloat(0f, 1f, infiniteRepeatable(tween(3600, easing = LinearEasing), RepeatMode.Restart), label = "sweep")
    Box(modifier.background(scrimTo)) {
        Row(Modifier.fillMaxSize()) {
            PANELS.forEachIndexed { i, res ->
                if (i > 0) Box(Modifier.width(2.dp).fillMaxHeight().background(scrimTo))
                Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
                    Image(
                        painterResource(res), null,
                        Modifier.fillMaxSize().graphicsLayer { scaleX = 1.18f; scaleY = 1.18f },
                        contentScale = ContentScale.Crop,
                        alignment = BiasAlignment(pan * (if (i == 1) -0.5f else 0.5f), 0f),
                        colorFilter = DESAT,
                        alpha = 0.92f,
                    )
                }
            }
        }
        Canvas(Modifier.fillMaxSize()) {
            var y = 0f
            while (y < size.height) {
                drawLine(Color(0x30000000), Offset(0f, y), Offset(size.width, y), strokeWidth = 1.5f)
                y += 4f
            }
            val sy = size.height * sweep
            drawLine(Color(0x22FFFFFF), Offset(0f, sy), Offset(size.width, sy), strokeWidth = 2f)
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(0f to Color(0x66000000), 0.45f to Color(0x22000000), 0.85f to scrimTo.copy(alpha = 0.92f), 1f to scrimTo)
            )
        )
    }
}

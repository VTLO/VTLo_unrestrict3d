package com.vtlo.unrestrict3d

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import kotlin.math.PI
import kotlin.math.sin

/**
 * The banner's dotted sine wave. It scrolls slowly; while the model is generating it gets a
 * second harmonic (the "TWO" shape in the banner) and runs faster.
 */
@Composable
fun DotWave(color: Color, busy: Boolean, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "wave")
    val phase by t.animateFloat(
        0f, (2 * PI).toFloat(),
        infiniteRepeatable(tween(if (busy) 1800 else 5200, easing = LinearEasing), RepeatMode.Restart), label = "phase",
    )
    Canvas(modifier) {
        val n = 160
        val mid = size.height / 2f
        val amp = size.height * 0.36f
        val r = 2.1f
        for (i in 0..n) {
            val x = size.width * i / n
            val a = i / n.toFloat() * 4f * 2f * PI.toFloat() / 2f + phase
            var y = sin(a)
            if (busy) y = 0.8f * y + 0.35f * sin(3f * a)
            drawCircle(color, r, Offset(x, mid - y * amp))
        }
    }
}

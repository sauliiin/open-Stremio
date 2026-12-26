package com.mdblisthub.tv.ui.home

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.IntSize
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Draws [veil] once into a small texture and paints that texture from then on.
 *
 * For the gradients over the hero artwork. They never change, but the artwork
 * under them moves on every frame, so the GPU was evaluating each multi-stop
 * gradient again for every pixel of the screen, sixty times a second. On a
 * Fire TV Stick 4K Max that alone kept the hero at about 24 fps.
 *
 * A gradient has no detail to lose, so a quarter of the resolution stretched
 * back with filtering looks the same. [veil] draws in full-size coordinates.
 */
internal fun Modifier.bakedVeil(veil: DrawScope.(Size) -> Unit): Modifier = drawWithCache {
    val full = size
    val width = ceil(full.width / BAKED_VEIL_DOWNSCALE).toInt().coerceAtLeast(1)
    val height = ceil(full.height / BAKED_VEIL_DOWNSCALE).toInt().coerceAtLeast(1)
    val texture = ImageBitmap(width, height)
    if (full.width > 0f && full.height > 0f) {
        CanvasDrawScope().draw(
            density = this,
            layoutDirection = layoutDirection,
            canvas = Canvas(texture),
            size = Size(width.toFloat(), height.toFloat()),
        ) {
            scale(width / full.width, height / full.height, pivot = Offset.Zero) { veil(full) }
        }
    }
    val target = IntSize(full.width.roundToInt(), full.height.roundToInt())
    onDrawBehind {
        drawImage(texture, dstSize = target, filterQuality = FilterQuality.Low)
    }
}

private const val BAKED_VEIL_DOWNSCALE = 4f

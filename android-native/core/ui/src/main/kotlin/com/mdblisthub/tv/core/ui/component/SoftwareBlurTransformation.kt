package com.mdblisthub.tv.core.ui.component

import android.graphics.Bitmap
import androidx.core.graphics.scale
import coil3.size.Size
import coil3.transform.Transformation

/**
 * A blur for devices below API 31, where `Modifier.blur` silently does nothing
 * — every Fire TV on Fire OS 8 or older among them.
 *
 * The work is done once per image, off the main thread, on a copy shrunk to
 * [BLUR_WIDTH_PX] wide. Being stretched back over the card is itself part of
 * the blur, and the result is small enough to cost next to nothing in Coil's
 * memory cache.
 */
class SoftwareBlurTransformation : Transformation() {

    override val cacheKey: String = "software-blur-$BLUR_WIDTH_PX-$BLUR_RADIUS_PX-$BLUR_PASSES"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val width = BLUR_WIDTH_PX
        val height = (input.height * width / input.width.coerceAtLeast(1)).coerceAtLeast(1)
        // Halving on the way down averages every source pixel; one big jump
        // would sample a few of them and leave blocky noise behind.
        var small = input
        while (small.width / 2 > width && small.height / 2 > 0) {
            small = small.scale(small.width / 2, small.height / 2)
        }
        small = small.scale(width, height)

        val pixels = IntArray(width * height)
        small.getPixels(pixels, 0, width, 0, 0, width, height)
        val blurred = boxBlur(pixels, width, height, BLUR_RADIUS_PX, BLUR_PASSES)
        return Bitmap.createBitmap(blurred, width, height, Bitmap.Config.ARGB_8888)
    }

    private companion object {
        const val BLUR_WIDTH_PX = 80
        const val BLUR_RADIUS_PX = 2
        const val BLUR_PASSES = 2
    }
}

/** Repeated box blur over opaque ARGB pixels, clamped at the edges. */
internal fun boxBlur(source: IntArray, width: Int, height: Int, radius: Int, passes: Int): IntArray {
    var current = source
    repeat(passes) {
        current = blurLines(current, width, height, radius, horizontal = true)
        current = blurLines(current, width, height, radius, horizontal = false)
    }
    return current
}

private fun blurLines(
    source: IntArray,
    width: Int,
    height: Int,
    radius: Int,
    horizontal: Boolean,
): IntArray {
    val out = IntArray(source.size)
    val count = radius * 2 + 1
    for (y in 0 until height) {
        for (x in 0 until width) {
            var red = 0
            var green = 0
            var blue = 0
            for (offset in -radius..radius) {
                val sampleX = if (horizontal) (x + offset).coerceIn(0, width - 1) else x
                val sampleY = if (horizontal) y else (y + offset).coerceIn(0, height - 1)
                val pixel = source[sampleY * width + sampleX]
                red += pixel shr 16 and 0xFF
                green += pixel shr 8 and 0xFF
                blue += pixel and 0xFF
            }
            out[y * width + x] = (0xFF shl 24) or
                (red / count shl 16) or (green / count shl 8) or (blue / count)
        }
    }
    return out
}

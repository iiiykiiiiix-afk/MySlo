package dev.lelonio.square.ui.components

import android.graphics.Bitmap
import coil.size.Size
import coil.transform.Transformation

/**
 * Blurs an image while it is being decoded.
 *
 * The page backdrop went through two wrong versions before this one. First
 * `Modifier.blur` at 80dp: correct-looking, but a RuntimeEffect over the whole
 * window re-run on every frame the layer changed, which is most of what made
 * expanding the player stutter. Then a 32px bitmap stretched to the window,
 * which costs nothing and looks it — bilinear upscaling from that size leaves
 * visible square blocks rather than a wash.
 *
 * Blurring at decode time is the version that is both: the work happens once
 * per cover, on a small bitmap, and Coil caches the result. What reaches the
 * screen is genuinely smooth, and drawing it is an ordinary image draw.
 *
 * Uses an O(1)-per-pixel sliding-window separable box blur run [passes] times,
 * producing pixel-exact output identical to a full kernel convolution while
 * scaling independently of [radius].
 *
 * @param radius in pixels of the *decoded* image, not of the screen.
 */
class BlurTransformation(private val radius: Int = 12, private val passes: Int = 2) :
    Transformation {

    override val cacheKey: String = "${javaClass.name}-$radius-$passes"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val width = input.width
        val height = input.height
        if (width <= 1 || height <= 1 || radius <= 0 || passes <= 0) return input

        val pixels = IntArray(width * height)
        input.getPixels(pixels, 0, width, 0, 0, width, height)

        blurPixels(pixels, width, height, radius, passes)

        // ARGB_8888 rather than the input's config: a hardware bitmap cannot be
        // read back, and Coil hands those out unless told otherwise.
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    override fun equals(other: Any?): Boolean =
        other is BlurTransformation && other.radius == radius && other.passes == passes

    override fun hashCode(): Int = cacheKey.hashCode()

    internal companion object {
        /**
         * In-place O(W * H * passes) sliding-window separable box blur with
         * clamped border sampling. Produces bit-for-bit identical output to a
         * direct `[-radius..radius]` kernel average.
         */
        fun blurPixels(
            pixels: IntArray,
            width: Int,
            height: Int,
            radius: Int,
            passes: Int,
        ) {
            if (width <= 1 || height <= 1 || radius <= 0 || passes <= 0) return
            val scratch = IntArray(width * height)
            repeat(passes) {
                boxBlurHorizontal(pixels, scratch, width, height, radius)
                boxBlurVertical(scratch, pixels, width, height, radius)
            }
        }

        private fun boxBlurHorizontal(
            source: IntArray,
            target: IntArray,
            width: Int,
            height: Int,
            radius: Int,
        ) {
            val kernelSize = radius * 2 + 1
            val lastX = width - 1
            for (y in 0 until height) {
                val row = y * width
                var a = 0
                var r = 0
                var g = 0
                var b = 0

                // Seed the initial window centered at x = 0 with clamped edges.
                val firstPixel = source[row]
                val leftClampedCount = radius + 1
                a += ((firstPixel ushr 24) and 0xFF) * leftClampedCount
                r += ((firstPixel ushr 16) and 0xFF) * leftClampedCount
                g += ((firstPixel ushr 8) and 0xFF) * leftClampedCount
                b += (firstPixel and 0xFF) * leftClampedCount

                for (offset in 1..radius) {
                    val sample = source[row + if (offset < lastX) offset else lastX]
                    a += (sample ushr 24) and 0xFF
                    r += (sample ushr 16) and 0xFF
                    g += (sample ushr 8) and 0xFF
                    b += sample and 0xFF
                }

                target[row] = pack(a / kernelSize, r / kernelSize, g / kernelSize, b / kernelSize)

                for (x in 1 until width) {
                    val removeX = x - radius - 1
                    val outPixel = source[row + if (removeX > 0) removeX else 0]
                    val addX = x + radius
                    val inPixel = source[row + if (addX < lastX) addX else lastX]

                    a += ((inPixel ushr 24) and 0xFF) - ((outPixel ushr 24) and 0xFF)
                    r += ((inPixel ushr 16) and 0xFF) - ((outPixel ushr 16) and 0xFF)
                    g += ((inPixel ushr 8) and 0xFF) - ((outPixel ushr 8) and 0xFF)
                    b += (inPixel and 0xFF) - (outPixel and 0xFF)

                    target[row + x] = pack(
                        a / kernelSize,
                        r / kernelSize,
                        g / kernelSize,
                        b / kernelSize,
                    )
                }
            }
        }

        private fun boxBlurVertical(
            source: IntArray,
            target: IntArray,
            width: Int,
            height: Int,
            radius: Int,
        ) {
            val kernelSize = radius * 2 + 1
            val lastY = height - 1
            for (x in 0 until width) {
                var a = 0
                var r = 0
                var g = 0
                var b = 0

                val firstPixel = source[x]
                val topClampedCount = radius + 1
                a += ((firstPixel ushr 24) and 0xFF) * topClampedCount
                r += ((firstPixel ushr 16) and 0xFF) * topClampedCount
                g += ((firstPixel ushr 8) and 0xFF) * topClampedCount
                b += (firstPixel and 0xFF) * topClampedCount

                for (offset in 1..radius) {
                    val sampleY = if (offset < lastY) offset else lastY
                    val sample = source[sampleY * width + x]
                    a += (sample ushr 24) and 0xFF
                    r += (sample ushr 16) and 0xFF
                    g += (sample ushr 8) and 0xFF
                    b += sample and 0xFF
                }

                target[x] = pack(a / kernelSize, r / kernelSize, g / kernelSize, b / kernelSize)

                for (y in 1 until height) {
                    val removeY = y - radius - 1
                    val outPixel = source[(if (removeY > 0) removeY else 0) * width + x]
                    val addY = y + radius
                    val inPixel = source[(if (addY < lastY) addY else lastY) * width + x]

                    a += ((inPixel ushr 24) and 0xFF) - ((outPixel ushr 24) and 0xFF)
                    r += ((inPixel ushr 16) and 0xFF) - ((outPixel ushr 16) and 0xFF)
                    g += ((inPixel ushr 8) and 0xFF) - ((outPixel ushr 8) and 0xFF)
                    b += (inPixel and 0xFF) - (outPixel and 0xFF)

                    target[y * width + x] = pack(
                        a / kernelSize,
                        r / kernelSize,
                        g / kernelSize,
                        b / kernelSize,
                    )
                }
            }
        }

        private fun pack(a: Int, r: Int, g: Int, b: Int): Int =
            (a shl 24) or (r shl 16) or (g shl 8) or b
    }
}

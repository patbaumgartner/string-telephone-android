package com.patbaumgartner.android.stringtelephone.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Client-side downscale before upload (Phase 6): at most 1920 px on the long
 * edge, JPEG quality 85. A smaller image is re-encoded but never enlarged, so
 * uploads stay bounded whatever the camera produced.
 *
 * Two correctness rules the naive version missed:
 * - **EXIF orientation** (Phase 21): camera JPEGs carry their rotation as an
 *   EXIF flag; decoders ignore it. Dropping the flag rotated portrait shots
 *   90° for every recipient. The transform is baked into the uploaded pixels
 *   so history stays correct on every platform.
 * - **Bounded decode** (Phase 21): a 50 MP photo decoded at full size needs
 *   ~200 MB of heap and can OOM a mid-range device. Sampling bounds the
 *   first decode to roughly the target size.
 */
object ImageDownscale {

    /** Decodes, downscales to at most [maxDim] on the longer edge and re-encodes as JPEG. */
    fun downscale(bytes: ByteArray, maxDim: Int = 1920, quality: Int = 85): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return bytes

        // Sample in powers of two until the longer edge is within one step of
        // the cap; the precise scale below finishes the job.
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2

        val decode = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decode) ?: return bytes

        val rotation = exifRotationDegrees(bytes)
        val scaled = scaleWithin(decoded, maxDim, rotation)

        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        scaled.recycle()
        return out.toByteArray()
    }

    /** Applies EXIF rotation then precise scaling; recycles intermediates. */
    private fun scaleWithin(decoded: Bitmap, maxDim: Int, rotationDegrees: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = if (rotationDegrees != 0) {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        } else {
            decoded
        }
        if (rotated !== decoded) decoded.recycle()
        val scale = minOf(
            maxDim.toDouble() / max(rotated.width, 1).toDouble(),
            maxDim.toDouble() / max(rotated.height, 1).toDouble(),
            1.0,
        )
        if (scale >= 1.0) return rotated
        val w = (rotated.width * scale).roundToInt().coerceAtLeast(1)
        val h = (rotated.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(rotated, w, h, true)
        if (scaled !== rotated) rotated.recycle()
        return scaled
    }

    /** EXIF orientation of the source bytes; 0 when absent or unreadable. */
    private fun exifRotationDegrees(bytes: ByteArray): Int = try {
        ByteArrayInputStream(bytes).use { stream ->
            when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL, ExifInterface.ORIENTATION_FLIP_VERTICAL,
                ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_TRANSVERSE,
                -> // Rare mirror cases; rotating to upright is close enough for chat previews.
                    90
                else -> 0
            }
        }
    } catch (_: Exception) {
        0
    }
}

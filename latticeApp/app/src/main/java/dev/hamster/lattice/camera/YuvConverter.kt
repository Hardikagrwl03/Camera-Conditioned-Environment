package dev.hamster.lattice.camera

import android.media.Image

/**
 * A YUV_420_888 frame copied out of its [Image], so the camera buffer can be returned straight away
 * and the slow conversion done later on another thread.
 */
class YuvFrame(
    val width: Int,
    val height: Int,
    val yBytes: ByteArray,
    val uBytes: ByteArray,
    val vBytes: ByteArray,
    val yRowStride: Int,
    val yPixelStride: Int,
    val uRowStride: Int,
    val uPixelStride: Int,
    val vRowStride: Int,
    val vPixelStride: Int,
)

fun copyYuv(image: Image): YuvFrame {
    val (y, u, v) = image.planes
    return YuvFrame(
        width = image.width,
        height = image.height,
        yBytes = ByteArray(y.buffer.remaining()).also { y.buffer.get(it) },
        uBytes = ByteArray(u.buffer.remaining()).also { u.buffer.get(it) },
        vBytes = ByteArray(v.buffer.remaining()).also { v.buffer.get(it) },
        yRowStride = y.rowStride,
        yPixelStride = y.pixelStride,
        uRowStride = u.rowStride,
        uPixelStride = u.pixelStride,
        vRowStride = v.rowStride,
        vPixelStride = v.pixelStride,
    )
}

fun yuv420ToArgb(image: Image): IntArray = yuv420ToArgb(copyYuv(image))

/**
 * Converts a YUV_420_888 frame to ARGB_8888 pixels.
 *
 * PNG output captures uncompressed YUV rather than JPEG precisely so the saved file carries no DCT
 * compression artifacts; re-wrapping a camera JPEG as PNG would keep the artifacts and only grow
 * the file. Chroma is still 4:2:0 subsampled — that is inherent to the capture format.
 *
 * Uses the standard integer BT.601 limited-range coefficients, and copies each plane into a
 * ByteArray first because per-pixel reads straight from a direct ByteBuffer are markedly slower.
 */
fun yuv420ToArgb(frame: YuvFrame): IntArray {
    val width = frame.width
    val height = frame.height
    val out = IntArray(width * height)

    val yBytes = frame.yBytes
    val uBytes = frame.uBytes
    val vBytes = frame.vBytes

    val yRowStride = frame.yRowStride
    val yPixelStride = frame.yPixelStride
    val uRowStride = frame.uRowStride
    val uPixelStride = frame.uPixelStride
    val vRowStride = frame.vRowStride
    val vPixelStride = frame.vPixelStride

    var index = 0
    for (row in 0 until height) {
        val yRowBase = row * yRowStride
        val uvRowBase = (row shr 1)
        val uRowBase = uvRowBase * uRowStride
        val vRowBase = uvRowBase * vRowStride
        for (col in 0 until width) {
            val yIdx = yRowBase + col * yPixelStride
            val uvCol = col shr 1
            val uIdx = uRowBase + uvCol * uPixelStride
            val vIdx = vRowBase + uvCol * vPixelStride

            // Planes can be shorter than stride * height on the last row; clamp defensively.
            val y = if (yIdx < yBytes.size) (yBytes[yIdx].toInt() and 0xFF) - 16 else 0
            val u = if (uIdx < uBytes.size) (uBytes[uIdx].toInt() and 0xFF) - 128 else 0
            val v = if (vIdx < vBytes.size) (vBytes[vIdx].toInt() and 0xFF) - 128 else 0

            val y1192 = 1192 * if (y < 0) 0 else y
            var r = (y1192 + 1634 * v) shr 10
            var g = (y1192 - 833 * v - 400 * u) shr 10
            var b = (y1192 + 2066 * u) shr 10

            if (r < 0) r = 0 else if (r > 255) r = 255
            if (g < 0) g = 0 else if (g > 255) g = 255
            if (b < 0) b = 0 else if (b > 255) b = 255

            out[index++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
    return out
}

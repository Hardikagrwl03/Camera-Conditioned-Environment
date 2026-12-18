package dev.hamster.lattice.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import dev.hamster.lattice.model.OutputFormat
import dev.hamster.lattice.model.SweepConfig
import dev.hamster.lattice.storage.CaptureRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

private const val TAG = "CameraController"

data class SweepProgress(
    val done: Int,
    val total: Int,
    val currentIso: Int,
    val currentExposureNs: Long,
    val currentFocus: Float,
    val unsettledCount: Int,
)

/** One frame off the camera: either an encoded JPEG, or an uncompressed capture not yet converted. */
sealed interface CapturedFrame {
    /** Sensor timestamp, equal to SENSOR_TIMESTAMP in the capture result this frame belongs to. */
    val timestampNs: Long

    class Jpeg(val bytes: ByteArray, override val timestampNs: Long) : CapturedFrame
    class Yuv(val yuv: YuvFrame, override val timestampNs: Long) : CapturedFrame
}

/**
 * How many captures may be converted, encoded and written at once while the camera carries on.
 *
 * Measured on an SM-S938U (4080 x 3060 frames, 512 MB large heap). At 2x scale, 2 / 3 / 4 / 5 saves
 * took about 0.66 / 0.63 / 0.50 / 0.48 s per capture, so a fifth buys nothing; four peaked at
 * 324 MB. At full resolution a third save was faster but reached 397 MB, too close to the limit.
 * Averaging already holds 150 MB of accumulators and peaked at 356 MB with a single save.
 */
fun concurrentSaves(downscale: Int, framesToAverage: Int): Int = when {
    framesToAverage > 1 -> 1
    downscale <= 1 -> 2
    else -> 4
}

class CameraOpenException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Single owner of all Camera2 state: device, session, preview/manual requests and the sweep loop.
 * All camera callbacks run on a dedicated background thread; callers drive this via suspend
 * functions from a coroutine (e.g. viewModelScope).
 */
class CameraController(private val cameraManager: CameraManager) {

    private val cameraThread = HandlerThread("camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val imageThread = HandlerThread("imageReader").apply { start() }
    private val imageHandler = Handler(imageThread.looper)

    var caps: CameraCapabilities? = null
        private set

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var stillReader: ImageReader? = null
    private var readerFormat: Int = ImageFormat.JPEG
    private var previewSurface: Surface? = null

    /** Frames from the still reader, waiting for [captureFrame] to pair them with their result. */
    private val stillFrames = Channel<CapturedFrame>(Channel.UNLIMITED)

    suspend fun open(cameraId: String): CameraCapabilities {
        val resolvedCaps = CameraCapabilitiesReader.read(cameraManager, cameraId)
        caps = resolvedCaps
        device = openDevice(cameraId)
        return resolvedCaps
    }

    @Suppress("MissingPermission")
    private suspend fun openDevice(id: String): CameraDevice = suspendCancellableCoroutine { cont ->
        try {
            cameraManager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cd: CameraDevice) {
                    if (cont.isActive) cont.resume(cd)
                }

                override fun onDisconnected(cd: CameraDevice) {
                    cd.close()
                    if (cont.isActive) cont.resumeWithException(CameraOpenException("Camera $id disconnected"))
                }

                override fun onError(cd: CameraDevice, error: Int) {
                    cd.close()
                    if (cont.isActive) cont.resumeWithException(CameraOpenException("Camera $id error code $error"))
                }
            }, cameraHandler)
        } catch (e: CameraAccessException) {
            cont.resumeWithException(CameraOpenException("Cannot access camera $id", e))
        }
    }

    /** Creates the capture session (preview + still output) and starts the automatic preview stream. */
    suspend fun startPreview(surface: Surface) {
        previewSurface = surface
        buildSession(readerFormat)
        startAutoPreviewRepeating()
    }

    /**
     * The still ImageReader's format is fixed when the capture session is configured, so switching
     * output format means tearing the session down and building a new one. Called before a sweep.
     */
    suspend fun ensureOutputFormat(format: OutputFormat) {
        if (format.readerFormat == readerFormat && session != null && stillReader != null) return
        Log.i(TAG, "Rebuilding capture session for ${format.label} (reader format ${format.readerFormat})")
        try {
            session?.close()
        } catch (e: Exception) {
            Log.w(TAG, "closing session before format switch failed", e)
        }
        session = null
        buildSession(format.readerFormat)
    }

    private suspend fun buildSession(format: Int) {
        val dev = device ?: error("Camera not open")
        val c = caps ?: error("Capabilities not loaded")
        val surface = previewSurface ?: error("Preview surface not set")

        stillReader?.close()
        val size = if (format == ImageFormat.JPEG) c.largestJpegSize else c.largestYuvSize
        // YUV frames are far larger in memory than encoded JPEGs, so keep fewer in flight.
        val maxImages = if (format == ImageFormat.JPEG) 4 else 2
        val reader = ImageReader.newInstance(size.width, size.height, format, maxImages)
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, imageHandler)
        stillReader = reader
        readerFormat = format

        session = createSession(dev, listOf(surface, reader.surface))
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            Log.w(TAG, "acquireNextImage failed, will wait for next frame", e)
            null
        } ?: return
        try {
            val frame = if (image.format == ImageFormat.JPEG) {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                CapturedFrame.Jpeg(bytes, image.timestamp)
            } else {
                CapturedFrame.Yuv(copyYuv(image), image.timestamp)
            }
            stillFrames.trySend(frame)
        } finally {
            image.close()
        }
    }

    private suspend fun createSession(dev: CameraDevice, surfaces: List<Surface>): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            val outputs = surfaces.map { OutputConfiguration(it) }
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                HandlerExecutor(cameraHandler),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (cont.isActive) cont.resume(s)
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (cont.isActive) cont.resumeWithException(CameraOpenException("Session configuration failed"))
                    }
                },
            )
            dev.createCaptureSession(config)
        }

    private fun buildAutoPreviewRequest(): CaptureRequest {
        val dev = device ?: error("Camera not open")
        val surface = previewSurface ?: error("Preview surface not set")
        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(surface)
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        return b.build()
    }

    fun startAutoPreviewRepeating() {
        val s = session ?: return
        try {
            s.setRepeatingRequest(buildAutoPreviewRequest(), null, cameraHandler)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "Failed to restart preview repeating request", e)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Session already closed while restarting preview", e)
        }
    }

    private data class ManualCapture(
        val request: CaptureRequest,
        val clampedIso: Int,
        val clampedExposureNs: Long,
        val clampedFocus: Float,
        /** Null when white balance was left on the device's AUTO, or the device cannot command it. */
        val kelvin: Double?,
    )

    /**
     * A no-op colour matrix, so a white balance sweep varies the channel gains and nothing else.
     * Rationals are (numerator, denominator) pairs in row-major order.
     */
    private val IDENTITY_COLOR_TRANSFORM = ColorSpaceTransform(
        intArrayOf(
            1, 1, 0, 1, 0, 1,
            0, 1, 1, 1, 0, 1,
            0, 1, 0, 1, 1, 1,
        ),
    )

    /** Both green channels take the same gain: this axis is white balance, not a green split. */
    private fun gainsFor(kelvin: Double): RggbChannelVector {
        val (r, g, b) = kelvinToGains(kelvin)
        return RggbChannelVector(r.toFloat(), g.toFloat(), g.toFloat(), b.toFloat())
    }

    private fun buildManualRequest(
        targets: List<Surface>,
        isoValue: Int,
        exposureNs: Long,
        focusDiopters: Float,
        kelvin: Double?,
        forStillCapture: Boolean,
    ): ManualCapture {
        val c = caps ?: error("Capabilities not loaded")
        val dev = device ?: error("Camera not open")

        val clampedIso = isoValue.coerceIn(c.sensitivityRange.lower, c.sensitivityRange.upper)
        val clampedExp = exposureNs.coerceIn(c.exposureTimeRangeNs.lower, c.exposureTimeRangeNs.upper)
        val maxFocus = if (c.minFocusDistanceDiopters <= 0f) 0f else c.minFocusDistanceDiopters
        val clampedFocus = focusDiopters.coerceIn(0f, maxFocus)

        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        targets.forEach { b.addTarget(it) }
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        if (kelvin == null || !c.supportsManualPostProcessing) {
            // The original behaviour, kept byte-for-byte. CONTROL_MODE is OFF above, which
            // overrides these two, so what the frames actually carry is the white balance the HAL
            // had converged to before the sweep took over — inherited, then held frozen. That is
            // stable across a sweep, which is why it is the default and why it is not "fixed".
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        } else {
            // Only gains vary: the transform is pinned to identity so the sweep moves white
            // balance alone rather than white balance and the colour matrix together.
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, false)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, IDENTITY_COLOR_TRANSFORM)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, gainsFor(kelvin))
        }
        b.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, clampedFocus)
        val frameDuration = (clampedExp + 10_000_000L).coerceAtMost(c.maxFrameDurationNs).coerceAtLeast(clampedExp)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDuration)
        if (c.supportsManualPostProcessing) {
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        }
        if (forStillCapture) {
            b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
        }
        val appliedKelvin = if (c.supportsManualPostProcessing) kelvin else null
        return ManualCapture(b.build(), clampedIso, clampedExp, clampedFocus, appliedKelvin)
    }

    private suspend fun captureOne(request: CaptureRequest): TotalCaptureResult = suspendCancellableCoroutine { cont ->
        val s = session ?: run {
            cont.resumeWithException(IllegalStateException("No active session"))
            return@suspendCancellableCoroutine
        }
        try {
            s.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    if (cont.isActive) cont.resume(result)
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure,
                ) {
                    if (cont.isActive) {
                        cont.resumeWithException(CameraOpenException("Capture failed, reason=${failure.reason}"))
                    }
                }
            }, cameraHandler)
        } catch (e: CameraAccessException) {
            cont.resumeWithException(e)
        }
    }

    private suspend fun captureFrame(request: CaptureRequest): Pair<TotalCaptureResult, CapturedFrame> {
        val result = captureOne(request)
        val expected = result.get(CaptureResult.SENSOR_TIMESTAMP)
        while (true) {
            val frame = stillFrames.receive()
            if (expected == null || frame.timestampNs == expected) return result to frame
            // An older frame was left behind by a capture that got cancelled; a newer one would
            // mean this capture's own image is missing, and waiting for it would never end.
            check(frame.timestampNs < expected) { "Image does not belong to the capture that was requested" }
        }
    }

    private fun discardStillFrames() {
        while (stillFrames.tryReceive().isSuccess) Unit
    }

    private fun checkSettled(
        result: TotalCaptureResult,
        iso: Int,
        exposureNs: Long,
        focus: Float,
        kelvin: Double?,
    ): Boolean {
        val actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
        val actualExp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val actualFocus = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        val lensState = result.get(CaptureResult.LENS_STATE)
        // Only meaningful when gains were commanded; a null read is tolerated rather than
        // reported as unsettled, the same way lensState is, because not every HAL populates
        // this key in every result.
        val gainsOk = if (kelvin == null) true else {
            val expected = gainsFor(kelvin)
            val actual = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
            actual == null ||
                (abs(actual.red - expected.red) < 0.01f && abs(actual.blue - expected.blue) < 0.01f)
        }
        // Sensors quantize exposure time to a line-time step, so it rarely lands on the exact
        // requested nanosecond value even once fully settled — allow a small relative tolerance
        // (with an absolute floor for very short exposures) instead of exact equality.
        val expTolerance = (exposureNs / 200).coerceAtLeast(1_000L)
        return isoMatches(actualIso, iso) &&
            actualExp != null && abs(actualExp - exposureNs) <= expTolerance &&
            actualFocus != null && abs(actualFocus - focus) < 0.01f &&
            (lensState == null || lensState == CameraMetadata.LENS_STATE_STATIONARY) &&
            gainsOk
    }

    private suspend fun settle(
        iso: Int,
        exposureNs: Long,
        focus: Float,
        kelvin: Double?,
        settleFrames: Int,
    ): Boolean {
        if (settleFrames <= 0) return true
        val surface = previewSurface ?: error("Preview surface not set")
        val manual = buildManualRequest(listOf(surface), iso, exposureNs, focus, kelvin, forStillCapture = false)

        var settled = false
        repeat(settleFrames) {
            val result = captureOne(manual.request)
            settled = checkSettled(result, manual.clampedIso, manual.clampedExposureNs, manual.clampedFocus, manual.kelvin)
        }
        var extra = 0
        while (!settled && extra < 8) {
            val result = captureOne(manual.request)
            settled = checkSettled(result, manual.clampedIso, manual.clampedExposureNs, manual.clampedFocus, manual.kelvin)
            extra++
        }
        return settled
    }

    /**
     * Runs the full ISO x exposure x focus sweep. [onCaptureWritten] is invoked once per output
     * image (after n-frame averaging) with the record and the encoded bytes to persist.
     *
     * Frames are captured strictly one at a time and in order, but converted, encoded and written
     * in the background so the camera does not sit idle meanwhile; see [concurrentSaves]. So
     * [onCaptureWritten] runs on background threads, possibly several at once and out of index
     * order. [onProgress] is never called concurrently, and counts captures already written.
     *
     * Every save that has started finishes before this returns or throws, cancellation included.
     * Restores the automatic preview stream when finished, cancelled, or on error.
     */
    suspend fun runSweep(
        config: SweepConfig,
        onProgress: suspend (SweepProgress) -> Unit,
        onCaptureWritten: suspend (CaptureRecord, ByteArray) -> Unit,
    ) {
        val c = caps ?: error("Capabilities not loaded")
        // Switching output format rebuilds the session, so do it before grabbing references.
        ensureOutputFormat(config.outputFormat)
        val reader = stillReader ?: error("Still reader not initialized")
        val s = session ?: error("No active session")

        var unsettledCount = 0
        var saved = 0
        val progressLock = Mutex()
        val saveSlots = Semaphore(concurrentSaves(config.downscale, config.framesToAverage))
        val total = config.totalCaptures

        val frameSize = if (config.outputFormat == OutputFormat.JPEG) c.largestJpegSize else c.largestYuvSize
        val (outputWidth, outputHeight) = downscaledSize(frameSize.width, frameSize.height, config.downscale)
        val avg = if (config.framesToAverage > 1) FrameAverager(frameSize.width, frameSize.height) else null

        try {
            s.stopRepeating()
            try {
                s.abortCaptures()
            } catch (e: CameraAccessException) {
                Log.w(TAG, "abortCaptures failed", e)
            }
            discardStillFrames()

            var index = 0
            // Focus stays outermost: moving the lens is the slowest transition. Colour gains
            // apply within a frame or two, so white balance sits above the two electronic axes
            // but below the mechanical one.
            coroutineScope {
                for (focus in config.focusValues) {
                    for (kelvin in config.whiteBalanceValues) {
                        for (iso in config.isoValues) {
                            for (exposureNs in config.exposureValuesNs) {
                                currentCoroutineContext().ensureActive()

                                val settled = settle(iso, exposureNs, focus, kelvin, config.settleFrames)
                                if (!settled) unsettledCount++

                                avg?.reset()
                                var firstResult: TotalCaptureResult? = null
                                var singleFrame: CapturedFrame? = null
                                var lastManual: ManualCapture? = null

                                for (frame in 0 until config.framesToAverage) {
                                    val manual = buildManualRequest(
                                        listOf(reader.surface), iso, exposureNs, focus, kelvin, forStillCapture = true,
                                    )
                                    lastManual = manual
                                    val (result, captured) = captureFrame(manual.request)
                                    if (firstResult == null) firstResult = result
                                    if (avg != null) {
                                        withContext(Dispatchers.Default) { avg.add(framePixels(captured).pixels) }
                                    } else {
                                        singleFrame = captured
                                    }
                                }

                                val manual = lastManual!!
                                val result = firstResult!!
                                val record = CaptureRecord(
                                    index = index,
                                    requestedIso = iso,
                                    actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                                    requestedExposureNs = exposureNs,
                                    actualExposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                                    requestedFocusDiopters = focus,
                                    actualFocusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                                    framesAveraged = config.framesToAverage,
                                    extension = config.outputFormat.extension,
                                    downscale = config.downscale,
                                    outputWidth = outputWidth,
                                    outputHeight = outputHeight,
                                    settled = settled,
                                    timestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: System.nanoTime(),
                                    requestedKelvin = manual.kelvin,
                                    // The gains that actually reached the sensor. Analysis should use
                                    // these rather than the requested kelvin, which is only a nominal
                                    // label on the gain family (see WhiteBalance.kt).
                                    actualColorGains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
                                        ?.let { listOf(it.red, it.greenEven, it.greenOdd, it.blue) },
                                    awbState = result.get(CaptureResult.CONTROL_AWB_STATE),
                                )
                                index++
                                val unsettledSoFar = unsettledCount
                                val frameToSave = singleFrame

                                // Waits here, holding just this one frame, when saving falls behind.
                                saveSlots.acquire()
                                // Read out before the next configuration resets the accumulator.
                                val averaged = avg?.let { withContext(Dispatchers.Default) { it.averagedPixels() } }
                                launch(Dispatchers.Default) {
                                    // A frame already captured is worth keeping even if the sweep is
                                    // cancelled meanwhile, and a half-written file never is.
                                    withContext(NonCancellable) {
                                        try {
                                            val bytes = encodeOutput(
                                                averaged = averaged,
                                                singleFrame = frameToSave,
                                                fullSize = frameSize,
                                                format = config.outputFormat,
                                                downscale = config.downscale,
                                            )
                                            onCaptureWritten(record, bytes)
                                        } finally {
                                            saveSlots.release()
                                        }
                                        progressLock.withLock {
                                            saved++
                                            onProgress(SweepProgress(saved, total, manual.clampedIso, manual.clampedExposureNs, manual.clampedFocus, unsettledSoFar))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            discardStillFrames()
            startAutoPreviewRepeating()
        }
    }

    fun stopSessionForTeardown() {
        try {
            session?.stopRepeating()
        } catch (e: Exception) {
            Log.w(TAG, "stopRepeating during teardown failed", e)
        }
    }

    fun close() {
        try {
            session?.close()
        } catch (e: Exception) {
            Log.w(TAG, "session close failed", e)
        }
        session = null
        stillReader?.close()
        stillReader = null
        try {
            device?.close()
        } catch (e: Exception) {
            Log.w(TAG, "device close failed", e)
        }
        device = null
        caps = null
        previewSurface = null
    }

    /**
     * Produces the bytes written to disk: downscale if asked, then encode. [averaged] replaces
     * [singleFrame] when several frames were averaged.
     *
     * The one path that avoids decoding entirely is a single JPEG frame destined for a JPEG file
     * at full resolution — re-encoding that would only add a generation of compression loss.
     * Downscaling necessarily gives that up, since the pixels have to be touched.
     */
    private fun encodeOutput(
        averaged: IntArray?,
        singleFrame: CapturedFrame?,
        fullSize: android.util.Size,
        format: OutputFormat,
        downscale: Int,
    ): ByteArray {
        if (averaged != null) {
            val scaled = boxDownscale(averaged, fullSize.width, fullSize.height, downscale)
            return encodePixels(scaled.pixels, scaled.width, scaled.height, format)
        }
        val frame = singleFrame!!
        if (downscale <= 1) return encodeSingle(frame, format)
        val full = framePixels(frame)
        val scaled = boxDownscale(full.pixels, full.width, full.height, downscale)
        return encodePixels(scaled.pixels, scaled.width, scaled.height, format)
    }

    /** A captured frame as pixels, decoding a JPEG only when that is the form it arrived in. */
    private fun framePixels(frame: CapturedFrame): PixelFrame = when (frame) {
        is CapturedFrame.Yuv -> PixelFrame(yuv420ToArgb(frame.yuv), frame.yuv.width, frame.yuv.height)
        is CapturedFrame.Jpeg -> {
            val bmp = android.graphics.BitmapFactory.decodeByteArray(frame.bytes, 0, frame.bytes.size)
                ?: error("Failed to decode captured JPEG")
            try {
                val px = IntArray(bmp.width * bmp.height)
                bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                PixelFrame(px, bmp.width, bmp.height)
            } finally {
                bmp.recycle()
            }
        }
    }

    /**
     * A single JPEG frame destined for a JPEG file is written through untouched — decoding and
     * re-encoding it would only add a generation of compression loss.
     */
    private fun encodeSingle(frame: CapturedFrame, format: OutputFormat): ByteArray {
        if (frame is CapturedFrame.Jpeg && format == OutputFormat.JPEG) return frame.bytes
        val full = framePixels(frame)
        return encodePixels(full.pixels, full.width, full.height, format)
    }

    fun shutdown() {
        close()
        cameraThread.quitSafely()
        imageThread.quitSafely()
    }
}

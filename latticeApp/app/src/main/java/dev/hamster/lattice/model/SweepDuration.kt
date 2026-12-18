package dev.hamster.lattice.model

/**
 * Expected wall-clock time for the whole sweep, in seconds.
 *
 * The camera and the saving work overlap, so whichever is slower sets the pace: at small output
 * sizes that is the camera, at large ones it is PNG compression. The constants are fitted to timed
 * sweeps of 12 MP frames on an SM-S938U and land within 20 % of all sixteen setting combinations
 * measured there; see SweepDurationTest. Another phone will differ, and they need measuring again
 * if the capture loop, the encoder or the number of parallel saves changes.
 */
val SweepConfig.estimatedSeconds: Double
    get() = if (totalCaptures == 0) 0.0 else totalCaptures * maxOf(cameraSeconds(), savingSeconds())

/** Time the camera needs for one capture: its warm-up frames, then the frames that are kept. */
private fun SweepConfig.cameraSeconds(): Double {
    // Each request takes a fixed time plus roughly two exposures.
    val exposure = exposureValuesNs.average() / 1e9
    val png = outputFormat == OutputFormat.PNG
    val settling = settleFrames * (0.085 + 1.9 * exposure)
    val keeping = when {
        // Every frame is converted and accumulated before the next; a JPEG is decoded first too.
        framesToAverage > 1 -> framesToAverage * ((if (png) 0.185 else 0.26) + 2.5 * exposure)
        !png -> 0.14 + 2.6 * exposure
        // Straight after a warm-up frame, the exposure is already paid for.
        settleFrames > 0 -> 0.06
        else -> 0.11 + 1.9 * exposure
    }
    return settling + keeping
}

/** Average time between finished saves. Saving JPEGs never holds the camera up. */
private fun SweepConfig.savingSeconds(): Double {
    val pixelShare = 1.0 / (downscale * downscale)
    return when {
        outputFormat != OutputFormat.PNG -> 0.0
        framesToAverage > 1 -> 0.4 + 3.5 * pixelShare
        else -> 2.3 * pixelShare
    }
}

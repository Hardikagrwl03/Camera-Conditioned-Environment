package dev.hamster.lattice.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepDurationTest {

    /** 13 ISO x 13 shutter (1-100 ms) x 22 focus, the sweep timed in full. */
    private fun sweep(format: OutputFormat, downscale: Int, settle: Int = 1, average: Int = 1) = SweepConfig(
        iso = GeometricAxis(mode = AxisMode.RANGE, start = 100.0, end = 1600.0, count = 13),
        exposure = GeometricAxis(mode = AxisMode.RANGE, start = 1e6, end = 1e8, count = 13),
        focus = FocusAxis(mode = AxisMode.LIST, list = (1..22).map { it * 0.4 }, maxDiopters = 10.0),
        framesToAverage = average,
        settleFrames = settle,
        outputFormat = format,
        downscale = downscale,
    )

    @Test
    fun fullSweep_matchesTheTimedRun() {
        // 3718 captures took 34.3 minutes on an SM-S938U.
        assertEquals(34.3, sweep(OutputFormat.PNG, 2).estimatedSeconds / 60, 3.0)
    }

    @Test
    fun estimate_isWithinTwentyPercentOfMeasuredRuns() {
        val png = OutputFormat.PNG
        val jpeg = OutputFormat.JPEG
        // Seconds per capture on an SM-S938U, over the same shutter values.
        val measured = listOf(
            sweep(png, 10, settle = 3) to 0.472,
            sweep(png, 10, settle = 0) to 0.155,
            sweep(png, 4) to 0.180,
            sweep(png, 3) to 0.216,
            sweep(png, 2) to 0.553,
            sweep(png, 2, settle = 5) to 0.723,
            sweep(png, 1) to 2.368,
            sweep(jpeg, 1) to 0.335,
            sweep(jpeg, 2) to 0.329,
            sweep(png, 3, settle = 2, average = 2) to 0.728,
            sweep(png, 2, average = 2) to 1.437,
            sweep(png, 2, average = 4) to 1.490,
            sweep(png, 2, average = 8) to 1.999,
            sweep(png, 1, average = 4) to 3.616,
            sweep(jpeg, 1, average = 4) to 1.439,
            sweep(jpeg, 3, settle = 3, average = 2) to 1.129,
        )
        for ((config, seconds) in measured) {
            val estimate = config.estimatedSeconds / config.totalCaptures
            assertTrue("$config: estimated $estimate, measured $seconds", estimate in seconds * 0.8..seconds * 1.2)
        }
    }

    @Test
    fun emptyAxis_takesNoTime() {
        val config = sweep(OutputFormat.PNG, 2).copy(exposure = GeometricAxis(mode = AxisMode.LIST))
        assertEquals(0.0, config.estimatedSeconds, 0.0)
    }
}

package dev.hamster.lattice.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettleToleranceTest {

    @Test
    fun isoMatches_acceptsTheRoundingMeasuredOnDevice() {
        // Requested to reported, from real SM-S938U manifests.
        val measured = listOf(
            100 to 100, 126 to 125, 141 to 140, 159 to 158, 200 to 199, 252 to 251, 283 to 281,
            317 to 315, 400 to 398, 504 to 501, 566 to 563, 635 to 632, 800 to 796, 1008 to 1002,
            1131 to 1123, 1270 to 1265, 1600 to 1592,
        )
        measured.forEach { (requested, actual) ->
            assertTrue("$requested reported as $actual", isoMatches(actual, requested))
        }
    }

    @Test
    fun isoMatches_rejectsThePreviousSweepValue() {
        // The case the check exists for: the sensor still holding the last setting.
        listOf(100, 126, 159, 200, 252, 317, 400, 504, 635, 800, 1008, 1270, 1600)
            .zipWithNext { previous, requested ->
                assertFalse("$previous held over for $requested", isoMatches(previous, requested))
            }
    }

    @Test
    fun isoMatches_rejectsAMissingValue() {
        assertFalse(isoMatches(null, 100))
    }
}

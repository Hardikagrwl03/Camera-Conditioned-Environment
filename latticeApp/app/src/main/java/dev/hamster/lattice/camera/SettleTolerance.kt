package dev.hamster.lattice.camera

import kotlin.math.abs

/**
 * Whether the sensitivity a capture reported counts as the one that was requested.
 *
 * Sensors quantize gain just as they quantize exposure time, so the applied ISO is often a step
 * below the requested one: an SM-S938U reports 1592 for 1600 and 125 for 126, and will keep doing
 * so however many frames are discarded waiting for it. Exact equality therefore marked 92% of a
 * 3718-capture sweep as unsettled and spent eight extra frames on each. The worst rounding seen is
 * 0.8%, so 1% accepts all of it while staying far below any step worth sweeping.
 *
 * Free of Android types so it can be unit tested on the JVM.
 */
fun isoMatches(actual: Int?, requested: Int): Boolean =
    actual != null && abs(actual - requested) <= (requested / 100).coerceAtLeast(1)

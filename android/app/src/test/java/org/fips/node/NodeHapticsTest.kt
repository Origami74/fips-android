package org.fips.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeHapticsTest {
    /** What VibrationEffect.createWaveform refuses, with and without a motor of variable strength. */
    @Test
    fun patternsArePlayable() {
        for (p in listOf(NodeHaptics.on, NodeHaptics.off)) {
            assertTrue(p.all { it.ms > 0 && it.amplitude in 0..255 })
            val duty = NodeHaptics.dutyCycled(p)
            assertEquals(p.sumOf { it.ms }, duty.sumOf { it.ms })
            assertTrue(duty.all { it.ms > 0 && it.amplitude in listOf(0, 255) })
        }
    }
}

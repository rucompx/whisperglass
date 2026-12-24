package com.whisperglass.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.Random
import kotlin.math.sqrt

class SpeakerTrackerTest {

    private val rnd = Random(3)

    private fun unit(v: FloatArray): FloatArray {
        val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
        return FloatArray(v.size) { v[it] / n }
    }

    private fun voice() = unit(FloatArray(512) { rnd.nextGaussian().toFloat() })

    /** Another clip of the same voice: cosine similarity to [v] is about [sim]. */
    private fun clipOf(v: FloatArray, sim: Float): FloatArray {
        val noise = voice()
        val side = sqrt(1 - sim * sim)
        return unit(FloatArray(v.size) { sim * v[it] + side * noise[it] })
    }

    @Test
    fun keepsTheNumberOfEachPerson() {
        val t = SpeakerTracker()
        val a = voice(); val b = voice()
        val idA = t.assign(a, 3000); val idB = t.assign(b, 3000)
        assertNotEquals(idA, idB)
        repeat(8) {
            assertEquals(idA, t.assign(clipOf(a, 0.7f), 2500))
            assertEquals(idB, t.assign(clipOf(b, 0.7f), 2500))
        }
    }

    @Test
    fun shortUnknownClipGetsNoNumber() {
        val t = SpeakerTracker()
        t.assign(voice(), 3000)
        assertEquals(SpeakerTracker.UNKNOWN, t.assign(voice(), 600))
    }

    @Test
    fun peekLearnsNothing() {
        val t = SpeakerTracker()
        val a = voice()
        assertEquals(SpeakerTracker.UNKNOWN, t.peek(a, 3000))
        val id = t.assign(a, 3000)
        assertEquals(id, t.peek(clipOf(a, 0.7f), 1000))
    }
}

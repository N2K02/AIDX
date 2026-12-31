package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForecastTest {
    private val film = 1000f / 24
    /** The real cost in this pretend video: 15 ms plus 0.6 ms per kilobyte. */
    private fun cost(bytes: Int) = 15f + 0.6f * bytes / 1000f

    private fun taught(sizes: List<Int>) = Forecast(film).apply { sizes.chunked(6).forEach { g -> g.forEach(::fed); measured(g.size, g.map(::cost).average().toFloat()) } }

    @Test fun learnsTheCostOfAPictureFromItsSize() {
        val dice = java.util.Random(1)
        val f = taught(List(600) { 20_000 + dice.nextInt(60_000) })
        assertTrue("trust ${f.trust}", f.trust > 0.8f)
        assertEquals(cost(200_000), f.next(List(8) { 200_000 }, 40f), 15f)
    }

    @Test fun saysNothingBeforeItKnowsEnough() {
        assertEquals(40f, Forecast(film).next(listOf(900_000), 40f), 0f)
        assertEquals(40f, taught(List(300) { 30_000 }).next(emptyList(), 40f), 0f)
    }

    @Test fun aWrongModelLosesItsSay() {
        val dice = java.util.Random(2)
        val f = Forecast(film)
        repeat(200) { repeat(6) { f.fed(dice.nextInt(200_000)) }; f.measured(6, 10f + dice.nextInt(200)) }
        assertTrue("trust ${f.trust}", f.trust < 0.3f)
    }

    @Test fun neverAsksForLessThanTheAverage() {
        val f = taught(List(600) { 20_000 + it % 7 * 9_000 })
        assertEquals(60f, f.next(listOf(100), 60f), 0f)
    }

    @Test fun seekingDoesNotMixUpPictures() {
        val f = taught(List(600) { 20_000 + it % 7 * 9_000 })
        val before = f.next(List(4) { 150_000 }, 30f)
        repeat(5) { f.fed(900_000) }
        f.forget()
        f.measured(6, 5f) // these pictures are unknown, so nothing is learned from them
        assertEquals(before, f.next(List(4) { 150_000 }, 30f), 0f)
    }

    /** Quiet scenes alternate with heavy ones. The forecast must reduce late pictures compared with only reacting. */
    @Test fun heavyScenesAreMetInTime() {
        fun late(useForecast: Boolean): Float {
            val e = Effort(2, 7, film)
            val f = Forecast(film)
            val ahead = 8
            fun size(i: Int) = if (i / 120 % 2 == 0) 25_000 else 260_000
            var ready = 8f; var done = 0f; var average = 0f; var missed = 0f; var fedUpTo = 0
            repeat(4 * 120) {
                val budget = 250f * e.threads * 0.8f
                var left = budget; var pictures = 0; var spent = 0f
                while (ready < 10f) {
                    val c = cost(size(done.toInt()))
                    if (left < c) break
                    left -= c; spent += c; pictures++; done++; ready++
                }
                while (fedUpTo < done.toInt() + ahead) f.fed(size(fedUpTo++))
                if (pictures > 0) { val ms = spent / pictures; f.measured(pictures, ms); average = if (average == 0f) ms else average * 0.8f + ms * 0.2f }
                val want = 250f / film
                missed += (want - ready).coerceAtLeast(0f)
                ready = (ready - want).coerceAtLeast(0f)
                val waiting = List(ahead) { size(done.toInt() + it) }
                e.update(ready.toInt(), 10, ahead, if (useForecast) f.next(waiting, average) else average, 0)
            }
            return missed
        }
        val reacting = late(false)
        val planning = late(true)
        assertTrue("late pictures: reacting $reacting, planning $planning", planning < reacting * 0.7f)
    }
}

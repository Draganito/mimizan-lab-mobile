package ch.bojovic.mimizanlab.ui

import ch.bojovic.mimizanlab.engine.PlateFilters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterFieldsTest {
    @Test
    fun equalFieldsWhileTheWidestWordFits() {
        val e = FilterFields.edges(300f, listOf(40f, 50f, 60f), 10f)
        assertEquals(listOf(0f, 100f, 200f, 300f), e.toList())
    }

    @Test
    fun elseEveryFieldItsOwnWordAndTheSpareShared() {
        // Five equal fields would be 60 wide: too narrow for the word of 70.
        val words = listOf(50f, 30f, 70f, 30f, 40f)
        val e = FilterFields.edges(300f, words, 10f)
        assertEquals(6, e.size)
        assertEquals(0f, e.first(), 0f)
        assertEquals(300f, e.last(), 0f)
        val spare = (300f - words.sum()) / 5
        for (k in words.indices) assertEquals(words[k] + spare, e[k + 1] - e[k], 1e-3f)
        for (k in words.indices) assertTrue("word $k has its room", e[k + 1] - e[k] >= words[k])
    }

    @Test
    fun aRowTooNarrowForItsWordsTakesTheSameShareOffEveryOne() {
        val words = listOf(50f, 30f, 70f, 30f, 40f)
        val e = FilterFields.edges(110f, words, 10f)
        assertEquals(110f, e.last(), 0f)
        for (k in words.indices) assertEquals(words[k] / 2, e[k + 1] - e[k], 1e-3f)
        // No room at all, as before the first layout: no field runs backwards.
        val none = FilterFields.edges(0f, words, 10f)
        for (k in words.indices) assertEquals(0f, none[k + 1] - none[k], 0f)
    }

    @Test
    fun aFingerFindsItsFieldAndStaysInTheRow() {
        val e = FilterFields.edges(300f, listOf(50f, 30f, 70f, 30f, 40f), 10f)
        for (k in 0 until 5) {
            assertEquals(k, FilterFields.index(e, (e[k] + e[k + 1]) / 2))
            assertEquals(k, FilterFields.index(e, e[k]))
        }
        assertEquals(0, FilterFields.index(e, -20f))
        assertEquals(4, FilterFields.index(e, 300f))
        assertEquals(4, FilterFields.index(e, 1000f))
    }

    @Test
    fun theLineMovesFromOneFieldToTheNext() {
        val e = floatArrayOf(0f, 100f, 140f, 300f)
        assertEquals(0f to 100f, FilterFields.span(e, 0f))
        assertEquals(100f to 40f, FilterFields.span(e, 1f))
        assertEquals(140f to 160f, FilterFields.span(e, 2f))
        val (left, width) = FilterFields.span(e, 0.5f)
        assertEquals(50f, left, 1e-3f)
        assertEquals(70f, width, 1e-3f)
        assertEquals(140f to 160f, FilterFields.span(e, 7f))
    }

    @Test
    fun theTwoRowsHoldEverySetOnce() {
        val rows = PlateSets.filters + PlateSets.looks
        assertEquals(PlateFilters.entries.toSet(), rows.toSet())
        assertEquals(PlateFilters.entries.size, rows.size)
        assertEquals(PlateFilters.entries.map { it.name.lowercase() }.toSet(), rows.map { Format.plateFilters(it).lowercase() }.toSet())
    }

    @Test
    fun cameraAndTheLooksStandOnTheMatrix() {
        assertTrue(PlateSets.needsMatrix(PlateFilters.CAMERA))
        assertTrue(PlateSets.looks.all(PlateSets::needsMatrix))
        assertEquals(listOf(PlateFilters.CAMERA), PlateSets.filters.filter(PlateSets::needsMatrix))
    }
}

package ch.bojovic.mimizanlab.ui

import ch.bojovic.mimizanlab.engine.PlateFilters

/**
 * The ways to the plate as the two rows show them: the three sets of
 * taking filters, and the five looks. Twin of the iOS `PlateFilters.sets`
 * and `.looks`.
 */
object PlateSets {
    val filters = listOf(PlateFilters.CAMERA, PlateFilters.WRATTEN, PlateFilters.CHANNELS)
    val looks = listOf(
        PlateFilters.STANDARD, PlateFilters.VIVID, PlateFilters.DOCUMENTARY, PlateFilters.ALBUM, PlateFilters.BLEACH,
    )

    /**
     * Camera and the looks are built on the camera's colour matrix;
     * without one the core gives the channels instead.
     */
    fun needsMatrix(f: PlateFilters): Boolean = f != PlateFilters.WRATTEN && f != PlateFilters.CHANNELS
}

/**
 * Where the fields of a filter row stand, in pixels from the row's left
 * edge. The numbers only, so they are tested without a screen. Twin of
 * the iOS `FilterFields` and of the desktop's strip.
 */
object FilterFields {
    /**
     * `words.size + 1` edges from 0 to `width`. Equal fields while the
     * widest word has its room (`pad` round it) in one; else every field
     * its own word, the room left over shared out evenly. A row too
     * narrow for its words takes the same share off every one.
     */
    fun edges(width: Float, words: List<Float>, pad: Float): FloatArray {
        val n = words.size.coerceAtLeast(1)
        val widest = words.maxOrNull() ?: 0f
        val sum = words.sum()
        val equal = (widest + pad) * n <= width
        val edges = FloatArray(n + 1)
        for (k in 0 until n) {
            val word = words.getOrNull(k) ?: 0f
            edges[k + 1] = edges[k] + when {
                equal -> width / n
                sum <= width -> word + (width - sum) / n
                else -> word * width / sum
            }
        }
        edges[n] = width
        return edges
    }

    /** The field under `x`; a finger drawn past an end stays in the last field. */
    fun index(edges: FloatArray, x: Float): Int {
        val n = edges.size - 1
        var i = 0
        while (i < n - 1 && x >= edges[i + 1]) i++
        return i
    }

    /**
     * Left edge and width of the field at `slide`, a field's number or a
     * place between two while the line under the chosen word moves over.
     */
    fun span(edges: FloatArray, slide: Float): Pair<Float, Float> {
        val n = edges.size - 1
        val s = slide.coerceIn(0f, (n - 1).toFloat())
        val a = s.toInt().coerceAtMost(n - 1)
        val b = (a + 1).coerceAtMost(n - 1)
        val t = s - a
        val left = edges[a] + (edges[b] - edges[a]) * t
        val wa = edges[a + 1] - edges[a]
        val wb = edges[b + 1] - edges[b]
        return left to wa + (wb - wa) * t
    }
}

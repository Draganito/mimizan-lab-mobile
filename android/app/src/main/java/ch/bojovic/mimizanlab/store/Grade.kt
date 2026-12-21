package ch.bojovic.mimizanlab.store

import ch.bojovic.mimizanlab.engine.Demosaic
import ch.bojovic.mimizanlab.engine.DevelopSettings
import ch.bojovic.mimizanlab.engine.Filter
import ch.bojovic.mimizanlab.engine.PeakLimits
import ch.bojovic.mimizanlab.engine.PeakMeasured
import ch.bojovic.mimizanlab.engine.PlateFilters
import ch.bojovic.mimizanlab.engine.PlateSpace
import ch.bojovic.mimizanlab.engine.Process
import org.json.JSONObject

/** The paper's two exposures, in stops from the base print. */
data class Grade(val soft: Double, val hard: Double) {
    fun toJson(): JSONObject = JSONObject().put("soft", soft).put("hard", hard)

    companion object {
        val BASE = Grade(0.0, 0.0)

        /** A grade from its object; null when the fields are not there. */
        fun fromJson(o: JSONObject, limit: Double): Grade? = runCatching {
            Grade(GradeMath.clampStops(o.getDouble("soft"), limit), GradeMath.clampStops(o.getDouble("hard"), limit))
        }.getOrNull()
    }
}

/**
 * The projector's two lamps on a plate: stops of exposure added to the
 * red and the blue positive before the paper, green the reference (the
 * core's `Developed.setLamps`, the desktop's two lamp bars). Twelfths of
 * a stop inside the core's ±`LAMP_LIMIT`. The monochrome negative does
 * not read them.
 */
data class Lamps(val red: Double, val blue: Double) {
    fun toJson(): JSONObject = JSONObject().put("red", red).put("blue", blue)

    companion object {
        val ZERO = Lamps(0.0, 0.0)

        /** The lamps from their object; a missing or damaged field is a lamp at zero. */
        fun fromJson(o: JSONObject, limit: Double): Lamps =
            Lamps(GradeMath.snapStops(o.optDouble("red", 0.0), limit), GradeMath.snapStops(o.optDouble("blue", 0.0), limit))
    }
}

/**
 * Peak on a print. Off applies nothing. Auto is the measurement of the
 * negative it is applied to. Custom is [radius] and [amount] by hand;
 * the two are carried for the other modes too, so a return to Custom
 * finds the pair again.
 */
data class Peak(val mode: PeakMode, val radius: Double, val amount: Double) {
    fun toJson(): JSONObject = JSONObject().put("mode", mode.name).put("radius", radius).put("amount", amount)

    /** Radius and amount the print uses. Auto without a measurement applies nothing. */
    fun applied(measured: PeakMeasured?): Pair<Double, Double> =
        when (mode) {
            PeakMode.OFF -> radius to 0.0
            PeakMode.AUTO -> (measured?.radius ?: radius) to (measured?.amount ?: 0.0)
            PeakMode.CUSTOM -> radius to amount
        }

    companion object {
        /** The standing Peak of [mode], with the pair a Custom print starts from when nothing was measured. */
        fun standing(mode: PeakMode, limits: PeakLimits) = Peak(mode, limits.radiusDefault, 0.0)

        /** Peak from its object; a missing or unknown field falls back to Auto, the default radius, no amount. */
        fun fromJson(o: JSONObject, limits: PeakLimits): Peak =
            Peak(
                GradeMath.enumOr(o.takeIf { it.has("mode") }?.optString("mode"), PeakMode.AUTO),
                GradeMath.clampPeakRadius(o.optDouble("radius", limits.radiusDefault), limits),
                GradeMath.clampPeakAmount(o.optDouble("amount", 0.0), limits),
            )
    }
}

/**
 * What one frame is printed with: the grade, Peak and the plate's two
 * lamps, the recipe beside the RAW. A new frame takes the standing ones
 * of the moment; the developer moves this frame's alone. Written to
 * `<name>.grade` by [Recipe] together with the frame's process and filter.
 */
data class Print(val grade: Grade, val peak: Peak, val lamps: Lamps = Lamps.ZERO)

/**
 * `<name>.grade` on disk: the grade's two exposures, `peak`, `lamps`
 * (`red` and `blue`, stops), and the process, filter, plate filters and
 * plate primaries the frame was last developed or re-mixed in (enum
 * names, as the iOS app writes them). Every field past `soft` and
 * `hard` is optional, so an older file reads: one from 0.15.0 has the
 * grade alone and takes the standing Peak; one from 0.17.9 or earlier
 * has no process and reads as Mono, Pan; one without `plateSpace` reads
 * as sRGB; one from 0.17.36 or earlier has no lamps and reads with both
 * at zero, which is how it was printed. One without `demosaic` reads as
 * the separation, which is how it was developed.
 */
object Recipe {
    fun toJson(print: Print, settings: DevelopSettings): JSONObject =
        print.grade.toJson()
            .put("peak", print.peak.toJson())
            .put("lamps", print.lamps.toJson())
            .put("process", settings.process.name)
            .put("filter", settings.filter.name)
            .put("plateFilters", settings.plateFilters.name)
            .put("plateSpace", settings.plateSpace.name)
            .put("demosaic", settings.demosaic.name)

    /** The print and the settings from the file's text; null when the text is not a recipe. */
    fun fromJson(
        text: String,
        limit: Double,
        limits: PeakLimits,
        standingPeak: Peak,
        lampLimit: Double,
    ): Pair<Print, DevelopSettings>? = runCatching {
        val o = JSONObject(text)
        val grade = Grade.fromJson(o, limit) ?: return null
        val peak = o.optJSONObject("peak")?.let { Peak.fromJson(it, limits) } ?: standingPeak
        val lamps = o.optJSONObject("lamps")?.let { Lamps.fromJson(it, lampLimit) } ?: Lamps.ZERO
        val settings = DevelopSettings(
            filter = GradeMath.enumOr(o.optString("filter"), Filter.NONE),
            process = GradeMath.enumOr(o.optString("process"), Process.MONO),
            plateFilters = GradeMath.enumOr(o.optString("plateFilters"), PlateFilters.CAMERA),
            plateSpace = GradeMath.enumOr(o.optString("plateSpace"), PlateSpace.SRGB),
            demosaic = GradeMath.enumOr(o.optString("demosaic"), Demosaic.SEPARATION),
        )
        Print(grade, peak, lamps) to settings
    }.getOrNull()
}

/**
 * The arithmetic of the grade, the zone strip and Peak, with every limit
 * passed in. [Prefs] fills the limits from the core; the JVM tests pass
 * their own, so nothing here needs the native library.
 */
object GradeMath {
    /** Twelfths of a stop, inside ±[limit]; a non-finite value snaps to zero. A lamp stands on these. */
    fun snapStops(v: Double, limit: Double): Double =
        (kotlin.math.round(finiteOrZero(v) * 12.0) / 12.0).coerceIn(-limit, limit)

    /**
     * A paper exposure as it stands, inside ±[limit]; a non-finite value
     * is zero. The grade is on twelfths, the two exposures are not: the
     * core's step puts them where the speed match of the grade lies,
     * between the twelfths ([Prefs.graded]). Snapped to twelfths, as
     * they were before, the print went lighter and darker from one
     * notch of grade to the next.
     */
    fun clampStops(v: Double, limit: Double): Double = finiteOrZero(v).coerceIn(-limit, limit)

    /** A lamp is on when it is off zero by at least half a twelfth of a stop. */
    fun lampOn(v: Double): Boolean = kotlin.math.abs(v) >= 1.0 / 24.0

    /** The lamp [delta] stops on from [v]: on the twelfth grid, inside ±[limit]. */
    fun shiftLamp(v: Double, delta: Double, limit: Double): Double = snapStops(finiteOrZero(v) + finiteOrZero(delta), limit)

    /**
     * Stops a finger drawn [dx] pixels along a lamp bar stands for, at
     * [stopPx] pixels to the stop, once it has left the dead zone of
     * [slop] pixels on the side it left it ([side], +1 or -1): the move
     * counts from the edge of the dead zone, so the lamp starts from
     * where it stood and not a slop further.
     */
    fun lampDragStops(dx: Float, side: Int, slop: Float, stopPx: Float): Double =
        if (stopPx > 0f) ((dx - side * slop) / stopPx).toDouble() else 0.0

    /**
     * What a double tap does to a lamp at [rest]: the lamp now, and what
     * is remembered. A lamp that is on goes to zero and is remembered;
     * one at zero comes back to what was remembered, or stays when
     * nothing was. The desktop lamp bar's double click.
     */
    fun lampDoubleTap(rest: Double, remembered: Double?): Pair<Double, Double?> =
        if (lampOn(rest)) 0.0 to rest else (remembered ?: 0.0) to remembered

    /**
     * Notches of grade a spread of two fingers by [scale] stands for, a
     * twelfth of a stop of hard light over soft each: spreading the ramp
     * is the softer paper, closing it the harder, one stop to the
     * doubling (half the earlier two-stop gain, so a full grade swing
     * may need two spreads). The step itself is the core's
     * ([Prefs.graded]). A scale that is no number is no spread.
     */
    fun spreadNotches(scale: Double): Int {
        val s = if (scale.isFinite()) scale.coerceIn(0.05, 20.0) else 1.0
        return Math.round(-12.0 * kotlin.math.log2(s)).toInt()
    }

    /** Linear value of the grey card: the core's `zone::GRAY_CARD`. */
    const val GREY_CARD: Double = 0.18

    /** Stops of the scene the paper strip shows under the grey card. */
    const val STRIP_BELOW: Double = 5.0

    /** Stops of the scene over the grey card: up to the clip, linear 1, where the negative ends. */
    val STRIP_ABOVE: Double = -kotlin.math.log2(GREY_CARD)

    /**
     * Where a grey [stops] from the grey card stands, as a part of the
     * strip's width. The card itself is at `stripFracOf(0.0)`, the mark.
     */
    fun stripFracOf(stops: Double): Double = (stops + STRIP_BELOW) / (STRIP_BELOW + STRIP_ABOVE)

    /**
     * Linear grey at [frac] of the strip's width: [STRIP_BELOW] stops
     * under the grey card at the left edge, the clip at the right.
     */
    fun stripLinearAt(frac: Double): Double =
        (GREY_CARD * Math.pow(2.0, frac * (STRIP_BELOW + STRIP_ABOVE) - STRIP_BELOW)).coerceIn(0.0, 1.0)

    /** The whole stops from the grey card that lie inside the strip, the edges left out: the ticks. */
    fun stripTicks(): List<Double> =
        generateSequence(1.0 - kotlin.math.ceil(STRIP_BELOW)) { it + 1.0 }.takeWhile { it < STRIP_ABOVE }.toList()

    /** A peak radius inside the core's range; a non-finite value is the default. */
    fun clampPeakRadius(v: Double, limits: PeakLimits): Double =
        (if (v.isFinite()) v else limits.radiusDefault).coerceIn(limits.radiusMin, limits.radiusMax)

    /** A peak amount inside the core's range; a non-finite value is zero. */
    fun clampPeakAmount(v: Double, limits: PeakLimits): Double = finiteOrZero(v).coerceIn(0.0, limits.amountMax)

    /**
     * The shot mode from the preferences as written by this or an earlier
     * version: the named mode, else the old stay-on-finder switch (on was
     * JPEG, off was Developer), else JPEG for a fresh install.
     */
    fun shotModeOf(named: String?, stayOnFinder: Boolean?): ShotMode {
        if (named != null) return enumOr(named, ShotMode.JPEG)
        if (stayOnFinder == null) return ShotMode.JPEG
        return if (stayOnFinder) ShotMode.JPEG else ShotMode.DEVELOPER
    }

    /**
     * The standing Peak mode the same way: the named mode, else the old
     * checkbox (on was the measurement, off was none), else Auto for a
     * fresh install. Custom is a frame's choice since 0.15.1, not a
     * standing one: a stored Custom reads as Auto.
     */
    fun peakModeOf(named: String?, peakOn: Boolean?): PeakMode {
        if (named != null) return enumOr(named, PeakMode.AUTO).takeIf { it != PeakMode.CUSTOM } ?: PeakMode.AUTO
        if (peakOn == null) return PeakMode.AUTO
        return if (peakOn) PeakMode.AUTO else PeakMode.OFF
    }

    /** A stored float that was never finite (a damaged preferences file) reads as zero. */
    fun finiteOrZero(v: Double): Double = if (v.isFinite()) v else 0.0

    inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
        name?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: default
}

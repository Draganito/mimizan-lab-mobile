package ch.bojovic.mimizanlab.store

import android.content.Context
import androidx.core.content.edit
import ch.bojovic.mimizanlab.engine.PeakLimits
import ch.bojovic.mimizanlab.engine.Demosaic
import ch.bojovic.mimizanlab.engine.Filter
import ch.bojovic.mimizanlab.engine.PlateFilters
import ch.bojovic.mimizanlab.engine.PlateSpace
import ch.bojovic.mimizanlab.engine.Process
import ch.bojovic.mimizanlab.engine.lampLimit
import ch.bojovic.mimizanlab.engine.paperGraded
import ch.bojovic.mimizanlab.engine.paperShifted
import ch.bojovic.mimizanlab.engine.paperStopLimit
import ch.bojovic.mimizanlab.engine.paperTimeReach
import ch.bojovic.mimizanlab.engine.peakLimits
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What a shot does. JPEG writes the picture and stays. Developer opens it. Raw keeps the frame. */
enum class ShotMode {
    JPEG, DEVELOPER, RAW;

    val label: String
        get() = when (this) {
            JPEG -> "JPEG"
            DEVELOPER -> "Developer"
            RAW -> "Raw"
        }
}

/** Peak on a print: off, the measurement of this negative, or a hand pair. */
enum class PeakMode {
    OFF, AUTO, CUSTOM;

    val label: String
        get() = when (this) {
            OFF -> "Off"
            AUTO -> "Auto"
            CUSTOM -> "Custom"
        }

    companion object {
        /** The modes a standing Peak can be: a hand pair belongs to one negative, so Custom is the developer's alone. */
        val STANDING = listOf(OFF, AUTO)
    }
}

/** The few settings that survive a restart. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("mimizan", Context.MODE_PRIVATE)

    private val _grade = MutableStateFlow(
        Grade(clampStops(finiteOrZero(sp.getFloat(KEY_SOFT, 0f))), clampStops(finiteOrZero(sp.getFloat(KEY_HARD, 0f)))),
    )
    /**
     * The standing grade: what the finder shows, what the automatic JPEG
     * prints, and where a new frame starts. A frame's own grade, moved in
     * the developer, lives with the frame ([RawCache]), not here. One
     * value, so a move of the zone strip is one emission for the
     * viewfinder and the sliders alike.
     */
    val grade: StateFlow<Grade> = _grade.asStateFlow()

    /** Both exposures at once: one write, one emission of [grade]. */
    fun setGrade(soft: Double, hard: Double) {
        val g = clampGrade(soft, hard)
        _grade.value = g
        sp.edit {
            putFloat(KEY_SOFT, g.soft.toFloat())
            putFloat(KEY_HARD, g.hard.toFloat())
        }
    }

    private val _lamps = MutableStateFlow(
        Lamps(snapLamp(finiteOrZero(sp.getFloat(KEY_LAMP_RED, 0f))), snapLamp(finiteOrZero(sp.getFloat(KEY_LAMP_BLUE, 0f)))),
    )
    /**
     * The standing lamps of the plate, red and blue: what the finder
     * shows in Color, what the automatic JPEG of a plate is printed
     * with, and where a new frame starts. A frame's own pair, moved in
     * the developer, lives with the frame. Both at zero on a fresh install.
     */
    val lamps: StateFlow<Lamps> = _lamps.asStateFlow()

    /** Both lamps at once: one write, one emission of [lamps]. */
    fun setLamps(red: Double, blue: Double) {
        val l = Lamps(snapLamp(red), snapLamp(blue))
        _lamps.value = l
        sp.edit {
            putFloat(KEY_LAMP_RED, l.red.toFloat())
            putFloat(KEY_LAMP_BLUE, l.blue.toFloat())
        }
    }

    private val _peakMode = MutableStateFlow(
        GradeMath.peakModeOf(sp.getString(KEY_PEAK_MODE, null), if (sp.contains(KEY_PEAK)) sp.getBoolean(KEY_PEAK, true) else null),
    )
    /**
     * The standing Peak, Off or Auto: what a new frame starts with and
     * the automatic JPEG applies. Auto measures each negative. A hand
     * pair is set in the developer and lives with the frame. Auto on a
     * fresh install.
     */
    val peakMode: StateFlow<PeakMode> = _peakMode.asStateFlow()

    fun setPeakMode(mode: PeakMode) {
        require(mode in PeakMode.STANDING) { "a standing Peak is Off or Auto" }
        _peakMode.value = mode
        sp.edit {
            putString(KEY_PEAK_MODE, mode.name)
            // Migration from the bool key is done; drop the leftover.
            remove(KEY_PEAK)
        }
    }

    /** What a frame taken now is printed with: the standing grade, the standing Peak and the standing lamps. */
    val standingPrint: Print get() = Print(_grade.value, standingPeak, _lamps.value)

    /** The standing Peak as a print carries it. */
    val standingPeak: Peak get() = Peak.standing(_peakMode.value, PEAK)

    private val _process = MutableStateFlow(GradeMath.enumOr(sp.getString(KEY_PROCESS, null), Process.MONO))
    /** The darkroom's process: the monochrome negative, or the three-colour plate. The next shot opens in it. */
    val process: StateFlow<Process> = _process.asStateFlow()

    fun setProcess(p: Process) {
        _process.value = p
        sp.edit { putString(KEY_PROCESS, p.name) }
    }

    private val _filter = MutableStateFlow(GradeMath.enumOr(sp.getString(KEY_FILTER, null), Filter.NONE))
    /** The monochrome taking filter in front of the lens: the finder shows it, the next shot is mixed with it, the developer may change it. */
    val filter: StateFlow<Filter> = _filter.asStateFlow()

    fun setFilter(f: Filter) {
        _filter.value = f
        sp.edit { putString(KEY_FILTER, f.name) }
    }

    private val _plateFilters = MutableStateFlow(GradeMath.enumOr(sp.getString(KEY_PLATE_FILTERS, null), PlateFilters.CAMERA))
    /** The plate's taking filters. */
    val plateFilters: StateFlow<PlateFilters> = _plateFilters.asStateFlow()

    fun setPlateFilters(f: PlateFilters) {
        _plateFilters.value = f
        sp.edit { putString(KEY_PLATE_FILTERS, f.name) }
    }

    private val _plateSpace = MutableStateFlow(GradeMath.enumOr(sp.getString(KEY_PLATE_SPACE, null), PlateSpace.SRGB))
    /** The plate's projection primaries, the colour space of the file. sRGB on the phone: the gallery shows it as it is. */
    val plateSpace: StateFlow<PlateSpace> = _plateSpace.asStateFlow()

    fun setPlateSpace(s: PlateSpace) {
        _plateSpace.value = s
        sp.edit { putString(KEY_PLATE_SPACE, s.name) }
    }

    private val _demosaic = MutableStateFlow(GradeMath.enumOr(sp.getString(KEY_DEMOSAIC, null), Demosaic.SEPARATION))
    /**
     * How a new frame is made, and a frame developed again from the roll.
     * Separation on a fresh install: the default bands. AMaZE can be
     * chosen; it is faster, and the paper is the same.
     */
    val demosaic: StateFlow<Demosaic> = _demosaic.asStateFlow()

    fun setDemosaic(d: Demosaic) {
        _demosaic.value = d
        sp.edit { putString(KEY_DEMOSAIC, d.name) }
    }

    private val _shotMode = MutableStateFlow(
        GradeMath.shotModeOf(
            sp.getString(KEY_SHOT_MODE, null),
            if (sp.contains(KEY_STAY_ON_FINDER)) sp.getBoolean(KEY_STAY_ON_FINDER, true) else null,
        ),
    )
    /**
     * What the shutter does. JPEG on a fresh install: the viewfinder is
     * already the paper, so the picture is written and the finder stays.
     */
    val shotMode: StateFlow<ShotMode> = _shotMode.asStateFlow()

    fun setShotMode(mode: ShotMode) {
        _shotMode.value = mode
        sp.edit { putString(KEY_SHOT_MODE, mode.name) }
    }

    private val _zebra = MutableStateFlow(sp.getBoolean(KEY_ZEBRA, true))
    /**
     * Overexposure marks on the finder. On for a fresh install: the
     * finder is the paper, and the marks are the one sign of lost
     * highlights before the shot.
     */
    val zebra: StateFlow<Boolean> = _zebra.asStateFlow()

    fun setZebra(on: Boolean) {
        _zebra.value = on
        sp.edit { putBoolean(KEY_ZEBRA, on) }
    }

    private val _grid = MutableStateFlow(sp.getBoolean(KEY_GRID, false))
    /** The rule of thirds on the finder. Off for a fresh install. */
    val grid: StateFlow<Boolean> = _grid.asStateFlow()

    fun setGrid(on: Boolean) {
        _grid.value = on
        sp.edit { putBoolean(KEY_GRID, on) }
    }

    private val _histogram = MutableStateFlow(sp.getBoolean(KEY_HISTOGRAM, false))
    /** The finder's histogram. Off for a fresh install. */
    val histogram: StateFlow<Boolean> = _histogram.asStateFlow()

    fun setHistogram(on: Boolean) {
        _histogram.value = on
        sp.edit { putBoolean(KEY_HISTOGRAM, on) }
    }

    /**
     * Whether the one-time note after the first JPEG shot (the frame stays
     * on the roll and can be printed again) has been shown. Not a flow:
     * read once, at the shot.
     */
    val rollHintShown: Boolean get() = sp.getBoolean(KEY_ROLL_HINT, false)

    fun markRollHintShown() = sp.edit { putBoolean(KEY_ROLL_HINT, true) }

    companion object {
        /** How far either paper exposure may move, in stops: the core's `paper::STOP_LIMIT`, asked once. */
        val STOP_LIMIT: Double = paperStopLimit()

        /**
         * How far one filter's time may stand when the grade and the exposure
         * both run to the end: the core's `paper::time_reach`. Wider than
         * [STOP_LIMIT], so a grade the core wrote is not cut back to the slider.
         */
        val TIME_REACH: Double = paperTimeReach()

        /** How far either lamp may move, in stops: the core's `print::LAMP_LIMIT`, asked once. */
        val LAMP_LIMIT: Double = lampLimit()

        /** A lamp on the twelfth grid inside ±[LAMP_LIMIT]; a non-finite value is zero. */
        fun snapLamp(v: Double): Double = GradeMath.snapStops(v, LAMP_LIMIT)

        /** The lamp [delta] stops on from [v], snapped and inside ±[LAMP_LIMIT]. */
        fun shiftLamp(v: Double, delta: Double): Double = GradeMath.shiftLamp(v, delta, LAMP_LIMIT)

        /** The range of the peak fields: the core's `recipe::PEAK_*`, asked once. */
        val PEAK: PeakLimits = peakLimits()

        /** A hand pair inside the core's ranges. */
        fun customPeak(radius: Double, amount: Double): Peak =
            Peak(PeakMode.CUSTOM, GradeMath.clampPeakRadius(radius, PEAK), GradeMath.clampPeakAmount(amount, PEAK))

        /**
         * [delta] stops more time on both exposures, snapped to a
         * twelfth: the core's drag, the one the desktop's strip takes.
         * The gap stays. The exposure, what both have beyond the
         * speed-matched pair of the grade, stops at ±[STOP_LIMIT]; one
         * filter's time may stand beyond it, inside [TIME_REACH]. Before,
         * each time was held inside ±[STOP_LIMIT] here. At grade 00 the
         * hard time stands three and a half stops under the base, so the
         * first move of a finger took the print half a stop along.
         */
        fun shiftGrade(soft: Double, hard: Double, delta: Double): Grade =
            paperShifted(soft, hard, delta).let { Grade(it.soft, it.hard) }

        /**
         * The pair [notches] twelfths of a stop harder, or softer below
         * zero, with the print's mid-grey left where it is: the core's
         * grade step, the one the desktop's wheel takes. The grade stops
         * at 00 and at 5. One filter's time may pass ±[STOP_LIMIT] and stays
         * inside [TIME_REACH].
         */
        fun graded(soft: Double, hard: Double, notches: Int): Grade =
            paperGraded(soft, hard, notches).let { Grade(it.soft, it.hard) }

        /** A paper exposure as it stands, inside ±[TIME_REACH]; a non-finite value is zero. */
        fun clampStops(v: Double): Double = GradeMath.clampStops(v, TIME_REACH)

        /** A grade, each exposure as it stands and inside ±[TIME_REACH]. */
        fun clampGrade(soft: Double, hard: Double): Grade = Grade(clampStops(soft), clampStops(hard))

        private fun finiteOrZero(v: Float): Double = GradeMath.finiteOrZero(v.toDouble())

        private const val KEY_SOFT = "paper_soft"
        private const val KEY_HARD = "paper_hard"
        private const val KEY_LAMP_RED = "lamp_red"
        private const val KEY_LAMP_BLUE = "lamp_blue"
        private const val KEY_PEAK = "peak_on"
        private const val KEY_PEAK_MODE = "peak_mode"
        private const val KEY_PROCESS = "process"
        private const val KEY_FILTER = "filter"
        private const val KEY_PLATE_FILTERS = "plate_filters"
        private const val KEY_PLATE_SPACE = "plate_space"
        private const val KEY_DEMOSAIC = "demosaic"
        private const val KEY_STAY_ON_FINDER = "stay_on_finder"
        private const val KEY_SHOT_MODE = "shot_mode"
        private const val KEY_ZEBRA = "finder_zebra"
        private const val KEY_GRID = "finder_grid"
        private const val KEY_HISTOGRAM = "finder_histogram"
        private const val KEY_ROLL_HINT = "hint_roll_shown"
    }
}

package ch.bojovic.mimizanlab.ui

import android.annotation.SuppressLint
import android.app.Application
import android.graphics.SurfaceTexture
import android.os.Build
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ch.bojovic.mimizanlab.camera.CameraController
import ch.bojovic.mimizanlab.camera.ExposureSettings
import ch.bojovic.mimizanlab.camera.FinderTone
import ch.bojovic.mimizanlab.camera.FlashMode
import ch.bojovic.mimizanlab.camera.IspColor
import ch.bojovic.mimizanlab.camera.LensInfo
import ch.bojovic.mimizanlab.engine.Darkroom
import ch.bojovic.mimizanlab.engine.Demosaic
import ch.bojovic.mimizanlab.engine.DevelopSettings
import ch.bojovic.mimizanlab.engine.PlateSpace
import ch.bojovic.mimizanlab.engine.Process
import ch.bojovic.mimizanlab.engine.mixWeights
import ch.bojovic.mimizanlab.engine.Filter
import ch.bojovic.mimizanlab.engine.PlateFilters
import ch.bojovic.mimizanlab.engine.paperLut
import ch.bojovic.mimizanlab.engine.plateLut
import ch.bojovic.mimizanlab.engine.plateWeights
import ch.bojovic.mimizanlab.store.Grade
import ch.bojovic.mimizanlab.store.Lamps
import ch.bojovic.mimizanlab.store.PeakMode
import ch.bojovic.mimizanlab.store.ShotMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

/** Viewfinder settings that are not camera state. */
data class ViewfinderSettings(
    val zebra: Boolean = false,
    val grid: Boolean = false,
    val showHistogram: Boolean = false,
)

class CameraViewModel(app: Application) : AndroidViewModel(app) {
    val controller = CameraController(app)
    val darkroom = Darkroom.get(app)
    val lenses: List<LensInfo> get() = controller.lenses
    val stream = controller.state
    val histogram = controller.histogram

    private val _lens = MutableStateFlow(lenses.firstOrNull())
    val lens: StateFlow<LensInfo?> = _lens.asStateFlow()

    private val _exposure = MutableStateFlow(ExposureSettings())
    val exposure: StateFlow<ExposureSettings> = _exposure.asStateFlow()

    /** What the next frame is developed with: the standing process, the mono filter and the plate's filters. */
    private val _develop = MutableStateFlow(darkroom.withStandingProcess(DevelopSettings()))
    val develop: StateFlow<DevelopSettings> = _develop.asStateFlow()

    private val _viewfinder = MutableStateFlow(
        ViewfinderSettings(
            zebra = darkroom.prefs.zebra.value,
            grid = darkroom.prefs.grid.value,
            showHistogram = darkroom.prefs.histogram.value,
        ),
    )
    val viewfinder: StateFlow<ViewfinderSettings> = _viewfinder.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    /** Set when a frame has been taken and the developer should open. */
    private val _pendingReview = MutableStateFlow<String?>(null)
    val pendingReview: StateFlow<String?> = _pendingReview.asStateFlow()

    /**
     * What the viewfinder shader applies to the camera preview: the still's
     * mix weights for the current filter and this frame's balance, pulled
     * back through the ISP's colour matrix, and the paper the automatic
     * JPEG uses; in the plate process the three taking filters the same
     * way, the red and the blue one under the standing lamps. Recomputed
     * when the ISP colour moves (white balance), a develop setting
     * changes, or the grade or a lamp changes; the grade is one value,
     * so the zone strip is one emission, and so are the two lamps.
     */
    val tone: StateFlow<FinderTone> = combine(
        controller.ispColor,
        _develop,
        combine(darkroom.prefs.grade, darkroom.prefs.lamps) { g, l -> g to l },
        _viewfinder,
        _lens,
    ) { color, dev, paper, vf, lens ->
        buildTone(color ?: IspColor.IDENTITY, dev, paper.first, paper.second, vf.zebra, lens)
    }.flowOn(Dispatchers.Default).stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        buildTone(
            IspColor.IDENTITY,
            _develop.value,
            darkroom.prefs.grade.value,
            darkroom.prefs.lamps.value,
            darkroom.prefs.zebra.value,
            _lens.value,
        ),
    )

    init {
        viewModelScope.launch { tone.collect { controller.tone = it } }
        // The review changes the standing process too; the viewfinder follows.
        viewModelScope.launch {
            combine(
                darkroom.prefs.process,
                darkroom.prefs.filter,
                darkroom.prefs.plateFilters,
                darkroom.prefs.plateSpace,
                darkroom.prefs.demosaic,
            ) { p, m, f, s, demo ->
                DevelopSettings(process = p, filter = m, plateFilters = f, plateSpace = s, demosaic = demo)
            }.collect { d ->
                _develop.update {
                    it.copy(
                        process = d.process,
                        filter = d.filter,
                        plateFilters = d.plateFilters,
                        plateSpace = d.plateSpace,
                        demosaic = d.demosaic,
                    )
                }
            }
        }
    }

    private var surface: SurfaceTexture? = null
    private var startJob: Job? = null

    private fun buildTone(
        color: IspColor,
        dev: DevelopSettings,
        pl: Grade,
        lamps: Lamps,
        zebra: Boolean,
        lens: LensInfo?,
    ): FinderTone {
        val params = darkroom.developParamsFor(Build.MANUFACTURER, Build.MODEL, lens?.cfa ?: 0, dev)
        val gains = color.gains.map { it.toDouble() }
        val w = try {
            mixWeights(params, gains)
        } catch (t: Throwable) {
            Log.w(TAG, "mix weights", t)
            ch.bojovic.mimizanlab.engine.Weights(0.25, 0.5, 0.25)
        }
        val weights = floatArrayOf(w.r.toFloat(), w.g.toFloat(), w.b.toFloat())
        // The plate: the three taking filters as `develop` will resolve
        // them for this lens's matrix, each pulled back like the mix.
        val plate = if (dev.isPlate) {
            try {
                val pw = plateWeights(params, gains, lens?.xyzToCam?.toList(), dev.plateFilters, dev.plateSpace)
                val out = FloatArray(9)
                for ((i, row) in listOf(pw.red, pw.green, pw.blue).withIndex()) {
                    val v = FinderTone.pullBack(floatArrayOf(row.r.toFloat(), row.g.toFloat(), row.b.toFloat()), color)
                    v.copyInto(out, 3 * i)
                }
                out
            } catch (t: Throwable) {
                Log.w(TAG, "plate weights", t)
                null
            }
        } else {
            null
        }
        val lut = paperLut(pl.soft, pl.hard, 4096u).toFloatArray()
        // The plate's positive under a lamp, as the plate's file holds it
        // (the still's preview): the paper's own table for the monochrome
        // negative, or when the table cannot be read.
        fun shown(lamp: Double): FloatArray =
            if (plate == null) lut
            else try {
                plateLut(pl.soft, pl.hard, 4096u, lamp, dev.plateSpace).toFloatArray()
            } catch (t: Throwable) {
                Log.w(TAG, "plate table", t)
                lut
            }
        val green = shown(0.0)
        fun under(lamp: Double): FloatArray = if (lamp == 0.0) green else shown(lamp)
        return FinderTone(
            v = FinderTone.pullBack(weights, color),
            lut = lut,
            zebra = if (zebra) 0.985f else 2f,
            plate = plate,
            lutGreen = green,
            lutRed = under(lamps.red),
            lutBlue = under(lamps.blue),
        )
    }

    fun onSurface(st: SurfaceTexture?) {
        surface = st
        if (st != null) restart() else stop()
    }

    fun selectLens(l: LensInfo) {
        if (_lens.value?.key == l.key) return
        _lens.value = l
        // Another lens, another range: back to the automatics.
        _exposure.value = ExposureSettings()
        restart()
    }

    fun nextLens() {
        val list = lenses
        if (list.size < 2) return
        val i = list.indexOfFirst { it.key == _lens.value?.key }
        selectLens(list[(i + 1) % list.size])
    }

    @SuppressLint("MissingPermission") // the screen only hands over a surface once CAMERA is granted
    private fun restart() {
        val st = surface ?: return
        val l = _lens.value ?: run { _message.value = "No RAW-capable camera"; return }
        startJob?.cancel()
        startJob = viewModelScope.launch {
            // The first lens a HAL lists is often a logical camera that
            // advertises RAW and then rejects the session. Try the rest
            // before giving up, and keep the one that actually opened.
            val order = listOf(l) + lenses.filter { it.key != l.key }
            var last: Throwable? = null
            for (candidate in order) {
                try {
                    controller.start(candidate, st)
                    controller.setExposure(_exposure.value)
                    if (candidate.key != l.key) {
                        _lens.value = candidate
                        _message.value = "${l.label} has no RAW session, opened ${candidate.label}"
                    }
                    return@launch
                } catch (e: SecurityException) {
                    _message.value = "Camera permission missing"
                    return@launch
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    Log.e(TAG, "start ${candidate.key}", t)
                    last = t
                }
            }
            _message.value = last?.message ?: "Camera failed"
        }
    }

    /** Back in the foreground: the camera again, and a development the background refused. */
    fun resume() {
        darkroom.resumeQueue()
        restart()
    }

    fun stop() {
        startJob?.cancel()
        viewModelScope.launch { controller.stop() }
    }

    fun setManual(iso: Int, exposureNs: Long) {
        _exposure.value = ExposureSettings(iso = iso, exposureNs = exposureNs)
        push()
    }

    fun setAuto() {
        _exposure.value = ExposureSettings()
        push()
    }

    /** Switch to manual seeded with the exposure the automatics chose. */
    fun enterManual() {
        val s = stream.value
        val l = _lens.value ?: return
        val iso = (s.iso ?: 100).coerceIn(l.isoRange.lower, l.isoRange.upper)
        val t = (s.exposureNs ?: 8_000_000L).coerceIn(l.exposureRangeNs.lower, l.exposureRangeNs.upper)
        setManual(iso, t)
    }

    private fun push() {
        val e = _exposure.value
        viewModelScope.launch { controller.setExposure(e) }
    }

    fun focusAt(x: Float, y: Float) {
        viewModelScope.launch { runCatching { controller.focusAt(x, y) } }
    }

    fun clearFocus() {
        viewModelScope.launch { runCatching { controller.clearFocusPoint() } }
    }

    /** Off, then auto, then always, then off again. */
    fun cycleFlash() {
        val next = when (stream.value.flash) {
            FlashMode.Off -> FlashMode.Auto
            FlashMode.Auto -> FlashMode.On
            FlashMode.On -> FlashMode.Off
        }
        viewModelScope.launch { controller.setFlash(next) }
    }

    fun setProcess(p: Process) = darkroom.prefs.setProcess(p)
    fun setFilter(f: Filter) = darkroom.prefs.setFilter(f)
    fun setPlateFilters(f: PlateFilters) = darkroom.prefs.setPlateFilters(f)
    fun setPlateSpace(s: PlateSpace) = darkroom.prefs.setPlateSpace(s)
    fun setDemosaic(d: Demosaic) = darkroom.prefs.setDemosaic(d)
    fun setGrade(soft: Double, hard: Double) = darkroom.prefs.setGrade(soft, hard)
    /** The standing lamps of the plate: the finder in Color, the automatic JPEG, and where a new frame starts. */
    fun setLamps(red: Double, blue: Double) = darkroom.prefs.setLamps(red, blue)
    fun setPeakMode(mode: PeakMode) = darkroom.prefs.setPeakMode(mode)
    fun setShotMode(mode: ShotMode) = darkroom.prefs.setShotMode(mode)
    fun toggleZebra() {
        val on = _viewfinder.updateAndGet { it.copy(zebra = !it.zebra) }.zebra
        darkroom.prefs.setZebra(on)
    }
    fun toggleGrid() {
        val on = _viewfinder.updateAndGet { it.copy(grid = !it.grid) }.grid
        darkroom.prefs.setGrid(on)
    }
    fun toggleHistogram() {
        val on = _viewfinder.updateAndGet { it.copy(showHistogram = !it.showHistogram) }.showHistogram
        darkroom.prefs.setHistogram(on)
    }

    /**
     * A still is under way, from the tap to the frame's hand-over. Set
     * here, on the main thread, before anything suspends: the stream's
     * `capturing` flips only once the controller holds its lock, and two
     * taps before that would both get through.
     */
    private val _shooting = MutableStateFlow(false)
    val shooting = _shooting.asStateFlow()
    private var reviewAfterCapture = false

    fun openLast() {
        if (_shooting.value) {
            reviewAfterCapture = true
            return
        }
        val name = darkroom.shots.value.firstOrNull()?.name ?: return
        darkroom.prepareReview(name)
        _pendingReview.value = name
    }

    fun capture() {
        val l = _lens.value ?: return
        if (_shooting.value || stream.value.capturing || pendingReview.value != null || stream.value.lens?.key != l.key) return
        _shooting.value = true
        val mode = darkroom.prefs.shotMode.value
        val settings = _develop.value.copy(autoJpeg = mode == ShotMode.JPEG)
        viewModelScope.launch {
            try {
                val frame = controller.capture(l.label)
                val name = darkroom.submit(frame, settings, developNow = mode != ShotMode.RAW || reviewAfterCapture)
                if (mode == ShotMode.DEVELOPER || reviewAfterCapture) _pendingReview.value = name
                // Once: a JPEG that came out wrong is not lost. The frame
                // is on the roll and prints again at another grade.
                if (mode == ShotMode.JPEG && !darkroom.prefs.rollHintShown) {
                    darkroom.prefs.markRollHintShown()
                    _message.value = "The frame stays on the roll. Open it there to print it again, at another grade."
                }
            } catch (t: Throwable) {
                Log.e(TAG, "capture", t)
                _message.value = t.message ?: "Capture failed"
            } finally {
                reviewAfterCapture = false
                _shooting.value = false
            }
        }
    }

    fun clearPendingReview() { _pendingReview.value = null }

    fun clearMessage() { _message.value = null }

    override fun onCleared() {
        controller.release()
    }

    private companion object {
        const val TAG = "CameraViewModel"
    }
}

package ch.bojovic.mimizanlab.engine

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import ch.bojovic.mimizanlab.raw.RawCapture
import ch.bojovic.mimizanlab.raw.RawMeta
import ch.bojovic.mimizanlab.store.Entitlements
import ch.bojovic.mimizanlab.store.Print
import ch.bojovic.mimizanlab.store.createEntitlements
import ch.bojovic.mimizanlab.store.MediaStoreWriter
import ch.bojovic.mimizanlab.store.Prefs
import ch.bojovic.mimizanlab.store.RawCache
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The darkroom's two processes: the monochrome negative, or the
 * three-colour plate (Prokudin-Gorsky's principle: three mixes of the
 * same separation, printed through the same paper into one RGB file).
 * A re-mix, not a re-development: the separation is the same.
 */
enum class Process { MONO, PLATE }

/**
 * How a frame is developed: the process and its filters, changeable in
 * review, and which reading of the mosaic the development starts from.
 * The balance is the camera's (the core's default).
 */
data class DevelopSettings(
    val filter: Filter = Filter.NONE,
    /** A JPEG shot writes the picture as soon as this development finishes. A frame opened from the roll leaves it for Export. */
    val autoJpeg: Boolean = false,
    val process: Process = Process.MONO,
    /** The plate's taking filters (only read in the plate process). */
    val plateFilters: PlateFilters = PlateFilters.CAMERA,
    /** The plate's primaries, the colour space of the file. */
    val plateSpace: PlateSpace = PlateSpace.SRGB,
    /** Separation, or AMaZE, before the same mix. A new frame and a frame developed again take the standing one. Separation on a fresh settings value. */
    val demosaic: Demosaic = Demosaic.SEPARATION,
) {
    val isPlate: Boolean get() = process == Process.PLATE
}

sealed interface ShotStatus {
    data object Saving : ShotStatus
    /** Frame in the cache (earlier run), negative not in memory. */
    data object Cached : ShotStatus
    data object Queued : ShotStatus
    data object Developing : ShotStatus
    data class Ready(val info: DevelopInfo) : ShotStatus
    data class Failed(val message: String) : ShotStatus
}

data class Shot(
    val name: String,
    val meta: RawMeta,
    val settings: DevelopSettings,
    /**
     * This print: its grade and Peak. A new frame takes the standing pair
     * of the moment; the developer moves this one alone, and the finder
     * and the next frame do not follow. Kept in the cache beside the frame.
     */
    val print: Print,
    val status: ShotStatus,
    val jpegUri: Uri? = null,
    val thumbnail: Bitmap? = null,
)

/** Index files may be recreated in any order. Keep the live record if
 * a frame was shot while the album was being scanned. Imported DNGs
 * only have whole seconds, then the sequence in MLM_date_time_2 wins. */
internal fun mergeRoll(live: List<Shot>, restored: List<Shot>): List<Shot> =
    (live + restored).distinctBy { it.name }.sortedWith(
        compareByDescending<Shot> { it.meta.capturedAtEpochMs }
            .thenByDescending { it.name.split('_').getOrNull(3)?.toIntOrNull() ?: 1 },
    )

/**
 * Process-wide state of the roll: what was shot, what is developed and the
 * one [Developed] negative that is kept in memory (the rest can be developed
 * again from the [RawCache]). The raw frame is the CFA DNG in
 * `Pictures/Mimizan Lab`. The [DevelopService] drains [runNext].
 */
class Darkroom private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val cache = RawCache(context)
    val media = MediaStoreWriter(context)
    val cameraFiles = CameraFiles(context)
    val prefs = Prefs(context)
    /** What may be exported at full size: the store's answer, or everything on the GitHub build. */
    val entitlements: Entitlements = createEntitlements(context)

    private val _shots = MutableStateFlow<List<Shot>>(emptyList())
    /** Newest first. */
    val shots: StateFlow<List<Shot>> = _shots.asStateFlow()

    private val _cacheBytes = MutableStateFlow(0L)
    /** Bytes of the DNGs in Pictures/Mimizan Lab. */
    val cacheBytes: StateFlow<Long> = _cacheBytes.asStateFlow()

    private val _current = MutableStateFlow<Negative?>(null)
    /** The developed negative held in memory (at most one). */
    val current: StateFlow<Negative?> = _current.asStateFlow()

    private val queue = ArrayDeque<String>()
    private val intakeLock = Mutex()
    private val queueLock = Mutex()
    private val developLock = Mutex()

    private val _benchmark = MutableStateFlow<SeparationBenchmark?>(null)
    internal val benchmark = _benchmark.asStateFlow()

    /** Keep the run alive across settings dismissals. Never queue a second tap behind the first. */
    internal fun runSeparationBenchmark(name: String) {
        val previous = _benchmark.value
        if (previous?.running == true || !separationBenchmarkEnabled()) return
        if (!_benchmark.compareAndSet(previous, SeparationBenchmark(name))) return
        scope.launch {
            val report = try {
                compareSeparation(name)
            } catch (t: Throwable) {
                "Could not benchmark $name: ${t.message ?: t.javaClass.simpleName}"
            }
            _benchmark.value = SeparationBenchmark(name, report)
        }
    }

    /** Share runNext's lock, not its queue, negative, print or export paths. */
    private suspend fun compareSeparation(name: String): String {
        if (!developLock.tryLock()) return "The darkroom is busy. Try again when it’s finished."
        try {
            val roll = shots.value
            if (roll.rollBusy) return "The darkroom is busy. Try again when it’s finished."
            val shot = roll.latestBenchmarkShot?.takeIf { it.name == name }
                ?: return "The latest frame changed. Check the roll and try again."
            val input = withContext(Dispatchers.IO) { cache.loadInput(name) }
                ?: return "Could not read $name.dng from the album."
            val params = paramsFor(shot.meta, shot.settings.copy(demosaic = Demosaic.SEPARATION))
            return separationReport(context, name, input, params)
        } finally {
            developLock.unlock()
        }
    }

    /**
     * A developed frame plus the identity it belongs to, and Peak's radius
     * and amount as measured on it (null when the measurement failed).
     */
    class Negative(
        val name: String,
        val developed: Developed,
        val info: DevelopInfo,
        val settings: DevelopSettings,
        val peak: PeakMeasured?,
    )

    init {
        scope.launch { restoreRoll() }
    }

    /** Album first, so a reinstall finds the DNGs, then the private index. */
    fun rescan() {
        scope.launch(Dispatchers.IO) { restoreRoll() }
    }

    private suspend fun restoreRoll() {
        withContext(Dispatchers.IO) { cache.adoptAlbum() }
        val standing = prefs.standingPrint
        val restored = cache.names().mapNotNull { name ->
            cache.loadMeta(name)?.let {
                val recipe = cache.loadRecipe(name, standing.peak)
                Shot(
                    name, it, recipe?.second ?: DevelopSettings(), recipe?.first ?: standing,
                    ShotStatus.Cached, thumbnail = cache.loadThumb(name),
                )
            }
        }
        if (restored.isNotEmpty()) _shots.update { mergeRoll(it, restored) }
        refreshCacheSize()
    }

    /**
     * Called from the camera: persists the frame, then queues the
     * development. The name is ready at once; two frames within one second
     * get `_2`, `_3`, so the roll never lists one name twice.
     */
    fun submit(capture: RawCapture, settings: DevelopSettings, developNow: Boolean = true): String {
        val meta = capture.meta()
        val print = prefs.standingPrint
        var name = nameFor(capture.capturedAtEpochMs)
        _shots.update { list ->
            val taken = list.mapTo(HashSet()) { it.name }
            var n = 2
            val base = name
            while (name in taken || cache.has(name)) name = "${base}_${n++}"
            listOf(Shot(name, meta, settings, print, ShotStatus.Saving)) + list
        }
        // Enter the FIFO mutex in shutter order. A slow write must not
        // enqueue an older shot after the new one and evict its negative.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            intakeLock.withLock {
                withContext(Dispatchers.IO) {
                    try {
                        cache.put(name, capture.pixels, meta, print, settings)
                    } catch (t: Throwable) {
                        Log.e(TAG, "save $name", t)
                        updateShot(name) { it.copy(status = ShotStatus.Failed(t.message ?: "could not save the frame")) }
                        return@withContext
                    }
                    syncWithCache()
                    if (developNow) enqueue(name, settings)
                    else updateShot(name) { it.copy(status = ShotStatus.Cached) }
                }
            }
        }
        return name
    }

    /** A thumbnail tap asks to see the picture, even for a Raw shot or
     * after a restart. Reuse a development already under way. */
    fun prepareReview(name: String) {
        scope.launch {
            intakeLock.withLock {
                val shot = shots.value.find { it.name == name } ?: return@launch
                if (current.value?.name != name && (shot.status == ShotStatus.Cached || shot.status is ShotStatus.Ready)) {
                    enqueue(name, shot.settings.copy(autoJpeg = false, demosaic = prefs.demosaic.value))
                }
            }
        }
    }

    /**
     * Forget a frame: its DNG leaves the album and the negative leaves memory.
     * Exported JPEGs and TIFFs stay.
     */
    fun delete(name: String) {
        scope.launch(Dispatchers.IO) {
            queueLock.withLock { queue.remove(name) }
            developLock.withLock {
                cache.remove(name)
                val prev = _current.getAndUpdate { if (it?.name == name) null else it }
                if (prev?.name == name) prev.developed.close()
                _shots.update { list -> list.filterNot { it.name == name } }
            }
            refreshCacheSize()
        }
    }

    /** Empty the roll: every DNG in the album goes. Exported JPEGs and TIFFs stay. */
    fun deleteAll() {
        scope.launch(Dispatchers.IO) {
            queueLock.withLock { queue.clear() }
            developLock.withLock {
                cache.removeAll()
                _current.getAndUpdate { null }?.developed?.close()
                _shots.value = emptyList()
            }
            refreshCacheSize()
        }
    }

    /** Drop list entries whose frame the cache has trimmed away. */
    private fun syncWithCache() {
        val names = cache.names().toSet()
        // Saving / Queued / Developing stay: the pixels may not be on disk
        // yet, or trim ran while the name was still in the queue. Without
        // them runNext could take a name off the queue and find no shot.
        _shots.update { list ->
            list.filter {
                it.name in names ||
                    it.status == ShotStatus.Saving ||
                    it.status == ShotStatus.Queued ||
                    it.status == ShotStatus.Developing
            }
        }
        refreshCacheSize()
    }

    private fun refreshCacheSize() {
        _cacheBytes.value = cache.sizeBytes()
    }

    /** `s` in the process the darkroom stands in now (a second development follows the switch made in review). */
    fun withStandingProcess(s: DevelopSettings): DevelopSettings = s.copy(
        process = prefs.process.value,
        filter = prefs.filter.value,
        plateFilters = prefs.plateFilters.value,
        plateSpace = prefs.plateSpace.value,
        demosaic = prefs.demosaic.value,
    )

    /** Develop (again) from the cache, e.g. with other settings. */
    fun redevelop(name: String, settings: DevelopSettings) {
        scope.launch { enqueue(name, settings) }
    }

    private suspend fun enqueue(name: String, settings: DevelopSettings) {
        queueLock.withLock {
            updateShot(name) { it.copy(settings = settings, status = ShotStatus.Queued) }
            if (name !in queue) queue.addLast(name)
        }
        DevelopService.start(context)
    }

    /** Develop the next queued frame; false when the queue is empty. */
    suspend fun runNext(onProgress: (String) -> Unit): Boolean {
        val name = queueLock.withLock { queue.removeFirstOrNull() } ?: return false
        val shot = _shots.value.firstOrNull { it.name == name }
        if (shot == null) {
            // The roll no longer lists it (deleted, or a race before the
            // sync kept Queued/Developing). Nothing to develop; go on.
            Log.w(TAG, "queued $name is gone from the roll")
            return true
        }
        onProgress(name)
        developLock.withLock {
            updateShot(name) { it.copy(status = ShotStatus.Developing) }
            // The development proper: anything thrown here is a failed
            // frame. The handle is closed unless it reached `_current`.
            var developed: Developed? = null
            try {
                val input = withContext(Dispatchers.IO) { cache.loadInput(name) } ?: error("frame not in the album")
                val params = paramsFor(shot.meta, shot.settings)
                val t0 = System.nanoTime()
                val d = develop(input, params)
                developed = d
                // This frame's lamps, whatever the process: the plate reads
                // them, and a switch to Color in the developer finds them.
                d.setLamps(shot.print.lamps.red, shot.print.lamps.blue)
                if (shot.settings.isPlate) {
                    // The plate is a re-mix of the separation just made.
                    val w = d.setPlate(shot.settings.plateFilters, shot.settings.plateSpace)
                    Log.i(TAG, "plate ${w.filters}: R ${w.red} G ${w.green} B ${w.blue}, lamps ${shot.print.lamps}")
                }
                val info = d.info()
                Log.i(TAG, "developed $name in ${(System.nanoTime() - t0) / 1_000_000} ms: ${info.timing}")
                // From here on the negative is good. The thumbnail, its
                // file, Peak's measurement and the JPEG each fail on their
                // own, with a log line, and the development stays Ready.
                val paper = shot.print.grade
                val thumb = runCatching { thumbnail(d, paper.soft, paper.hard) }
                    .onFailure { Log.w(TAG, "thumbnail $name", it) }
                    .getOrNull()
                if (thumb != null) {
                    runCatching { cache.saveThumb(name, thumb) }.onFailure { Log.w(TAG, "thumbnail file $name", it) }
                }
                // Peak's radius and amount for this negative, as the
                // desktop measures them on opening a picture. Measured
                // whatever the mode: review can switch to Auto without a
                // second pass.
                val peak = measurePeak(d, name, paper.soft, paper.hard)
                // Replace the negative kept in memory.
                _current.getAndUpdate { Negative(name, d, info, shot.settings, peak) }?.developed?.close()
                developed = null
                updateShot(name) { it.copy(status = ShotStatus.Ready(info), thumbnail = thumb ?: it.thumbnail) }
                // A second development of the same frame does not add a second JPEG.
                if (shot.settings.autoJpeg && shot.jpegUri == null) {
                    val applied = shot.print.peak.applied(peak)
                    runCatching {
                        exportJpeg(
                            d, name, suffixFor(shot.settings, info),
                            soft = paper.soft, hard = paper.hard,
                            peakRadius = applied.first, peakAmount = applied.second,
                            binned = !entitlements.fullResolution.value,
                        )
                    }.onSuccess { uri -> updateShot(name) { it.copy(jpegUri = uri) } }
                        .onFailure { Log.e(TAG, "automatic JPEG $name", it) }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "develop $name", t)
                developed?.close()
                updateShot(name) { it.copy(status = ShotStatus.Failed(t.message ?: t.javaClass.simpleName)) }
            }
        }
        return true
    }

    /**
     * Start the service for frames still queued. A foreground start is
     * refused while the app is in the background, so a frame queued at the
     * wrong moment waits here; the camera calls this when it comes back.
     */
    fun resumeQueue() {
        scope.launch {
            if (queueLock.withLock { queue.isNotEmpty() }) DevelopService.start(context)
        }
    }

    /** The same, before any frame exists: camera file by device and sensor CFA. */
    fun developParamsFor(make: String, model: String, cfa: Int, s: DevelopSettings): DevelopParams =
        defaultDevelopParams().copy(
            filter = s.filter,
            cameraFileJson = cameraFiles.forModel(make, model, RawMeta.patternOf(cfa)),
            demosaic = s.demosaic,
        )

    private fun paramsFor(meta: RawMeta, s: DevelopSettings): DevelopParams =
        developParamsFor(meta.make, meta.model, meta.cfa, s)

    /**
     * The developer moved this frame's print: the roll's entry and the
     * file beside the frame follow. The standing grade and Peak are not touched.
     */
    fun setPrint(name: String, print: Print) {
        updateShot(name) { it.copy(print = print) }
        saveRecipe(name)
    }

    /**
     * The developer re-mixed this frame in another process or filter: the
     * roll's entry says so, and a development from the cache later starts
     * from it.
     */
    fun setSettings(name: String, process: Process, filter: Filter, plateFilters: PlateFilters, plateSpace: PlateSpace) {
        updateShot(name) {
            it.copy(settings = it.settings.copy(process = process, filter = filter, plateFilters = plateFilters, plateSpace = plateSpace))
        }
        saveRecipe(name)
    }

    private fun saveRecipe(name: String) {
        val shot = _shots.value.firstOrNull { it.name == name } ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { cache.saveRecipe(name, shot.print, shot.settings) }.onFailure { Log.w(TAG, "recipe file $name", it) }
        }
    }

    private var thumbJob: Job? = null

    /**
     * The roll's thumbnail of a frame whose grade moved in the developer,
     * from the preview it shows. The roll sees every move; the file is
     * written once the slider rests.
     */
    fun setThumbnail(name: String, preview: Bitmap) {
        val thumb = thumbnailOf(preview)
        updateShot(name) { it.copy(thumbnail = thumb) }
        thumbJob?.cancel()
        thumbJob = scope.launch(Dispatchers.IO) {
            delay(400)
            runCatching { cache.saveThumb(name, thumb) }.onFailure { Log.w(TAG, "thumbnail file $name", it) }
        }
    }

    /**
     * 256 px box of the preview, grey or, in the plate process, colour.
     * The core picks the pixels and puts only those through the paper.
     */
    private fun thumbnail(d: Developed, soft: Double, hard: Double): Bitmap {
        return if (d.info().plate != null) {
            val g = d.thumbnailRgb(soft, hard, THUMB_BOX.toUInt())
            subsampled(g.width.toInt(), g.height.toInt()) { i ->
                val r = g.data[3 * i].toInt() and 0xFF
                val gg = g.data[3 * i + 1].toInt() and 0xFF
                val b = g.data[3 * i + 2].toInt() and 0xFF
                (0xFF shl 24) or (r shl 16) or (gg shl 8) or b
            }
        } else {
            val g = d.thumbnail(soft, hard, THUMB_BOX.toUInt())
            subsampled(g.width.toInt(), g.height.toInt()) { i ->
                val v = g.data[i].toInt() and 0xFF
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
    }

    /** The same box from a preview bitmap already drawn. */
    private fun thumbnailOf(preview: Bitmap): Bitmap {
        val w = preview.width
        val h = preview.height
        val px = IntArray(w * h)
        preview.getPixels(px, 0, w, 0, 0, w, h)
        return subsampled(w, h) { px[it] }
    }

    /** Every `scale`-th pixel of a `sw × sh` picture so the longer edge fits [THUMB_BOX] px; [argb] reads pixel index `i`. */
    private inline fun subsampled(sw: Int, sh: Int, argb: (Int) -> Int): Bitmap {
        // The preview planes are 2048 px; the thumbnail is a 256 px box.
        val scale = maxOf(1, (maxOf(sw, sh) + THUMB_BOX - 1) / THUMB_BOX)
        val w = sw / scale
        val h = sh / scale
        val px = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * scale * sw
            for (x in 0 until w) px[y * w + x] = argb(row + x * scale)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Peak's radius and amount on `d` at the settings exposures; null (and
     * a log line) when the measurement throws, so a development never
     * fails on its sharpening.
     */
    private fun measurePeak(d: Developed, name: String, soft: Double, hard: Double): PeakMeasured? = try {
        val t0 = System.nanoTime()
        val m = d.measurePeak(soft, hard)
        Log.i(TAG, "peak $name: radius ${m.radius} px, amount ${m.amount}, found ${m.found}, ${(System.nanoTime() - t0) / 1_000_000} ms")
        m
    } catch (t: Throwable) {
        Log.w(TAG, "peak $name", t)
        null
    }

    /**
     * The JPEG into the album, Peak's high-pass applied when `peakAmount`
     * > 0 (`peakRadius` in pixels of the negative); at full size, or
     * `binned` to half the edge (the free print). In the plate process the
     * file is RGB with the plate's profile. `suffix` names the filter or
     * the plate in the file name ([suffixFor]).
     */
    fun exportJpeg(
        d: Developed,
        name: String,
        suffix: String,
        soft: Double,
        hard: Double,
        peakRadius: Double,
        peakAmount: Double,
        binned: Boolean,
    ): Uri = exportPrint(name, suffix, "jpg", MediaStoreWriter.MIME_JPEG) { path ->
        d.exportJpeg(path, soft, hard, peakRadius, peakAmount, binned)
    }

    /** The same picture as a 16-bit TIFF (RGB for a plate). */
    fun exportTiff(
        d: Developed,
        name: String,
        suffix: String,
        soft: Double,
        hard: Double,
        peakRadius: Double,
        peakAmount: Double,
    ): Uri = exportPrint(name, suffix, "tif", MediaStoreWriter.MIME_TIFF) { path ->
        d.exportTiff16(path, soft, hard, peakRadius, peakAmount)
    }

    /** Rust writes to a path: a scratch file in the app cache, then the copy into the album. */
    private fun exportPrint(name: String, suffix: String, ext: String, mime: String, write: (String) -> Unit): Uri {
        val fileName = "$name$suffix.$ext"
        val tmp = File(context.cacheDir, fileName)
        try {
            write(tmp.absolutePath)
            return media.importFile(tmp, fileName, mime)
        } finally {
            tmp.delete()
        }
    }

    /**
     * Linear negative + saturation mask, the desktop interchange format. In
     * the plate process the stacked three-frame plate (`<name>.plate.tif`),
     * which `mimizan print` prints in colour.
     */
    fun exportNegative(d: Developed, name: String): List<Uri> {
        val stem = if (d.info().plate != null) "$name.plate" else "$name.negative"
        val tmp = File(context.cacheDir, "$stem.tif")
        val mask = File(context.cacheDir, "$stem.mask.tif")
        try {
            d.exportNegative(tmp.absolutePath)
            val uris = mutableListOf(media.importFile(tmp, "$stem.tif", MediaStoreWriter.MIME_TIFF))
            if (mask.exists()) uris += media.importFile(mask, "$stem.mask.tif", MediaStoreWriter.MIME_TIFF)
            return uris
        } finally {
            tmp.delete(); mask.delete()
        }
    }

    private fun updateShot(name: String, f: (Shot) -> Shot) {
        _shots.update { list -> list.map { if (it.name == name) f(it) else it } }
    }

    companion object {
        private const val TAG = "Darkroom"
        /** The longer edge of the roll's thumbnail, pixels. */
        private const val THUMB_BOX = 256
        @Volatile private var instance: Darkroom? = null
        fun get(context: Context): Darkroom =
            instance ?: synchronized(this) { instance ?: Darkroom(context.applicationContext).also { instance = it } }

        private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US).withZone(ZoneId.systemDefault())
        fun nameFor(epochMs: Long) = "MLM_" + stamp.format(Instant.ofEpochMilli(epochMs))

        fun suffixFor(filter: Filter): String = when (filter) {
            Filter.NONE -> ""
            Filter.YELLOW8 -> "_Y8"
            Filter.YELLOW_GREEN11 -> "_YG11"
            Filter.ORANGE16 -> "_O16"
            Filter.RED25 -> "_R25"
            Filter.GREEN58 -> "_G58"
            Filter.BLUE47 -> "_B47"
        }

        /** The plate in the file name, by the set the frame resolved to. */
        fun suffixFor(plate: PlateState): String = when (plate.weights.filters) {
            PlateFilters.CAMERA -> "_plate"
            PlateFilters.WRATTEN -> "_plate_wratten"
            PlateFilters.CHANNELS -> "_plate_channels"
            PlateFilters.STANDARD -> "_plate_standard"
            PlateFilters.VIVID -> "_plate_vivid"
            PlateFilters.DOCUMENTARY -> "_plate_documentary"
            PlateFilters.ALBUM -> "_plate_album"
            PlateFilters.BLEACH -> "_plate_bleach"
        }

        /** The file-name suffix of a development as it stands: the plate it is in, else its filter. */
        fun suffixFor(settings: DevelopSettings, info: DevelopInfo): String =
            info.plate?.let { suffixFor(it) } ?: suffixFor(settings.filter)
    }
}

/** Camera files shipped in `assets/cameras`, matched on make + model. */
class CameraFiles(private val context: Context) {
    private val files: List<Pair<JSONObject, String>> by lazy {
        val am = context.assets
        (am.list("cameras") ?: emptyArray()).filter { it.endsWith(".json") }.mapNotNull { f ->
            runCatching {
                val text = am.open("cameras/$f").bufferedReader().readText()
                JSONObject(text) to text
            }.getOrNull()
        }
    }

    /**
     * The file for this make/model whose `bayer_phase` matches the frame
     * (the core refuses a mismatch, so a wrong file is worse than none).
     */
    fun forModel(make: String, model: String, pattern: BayerPattern): String? {
        val m = make.trim().lowercase()
        val mo = model.trim().lowercase()
        return files.firstOrNull { (o, _) ->
            o.optString("make").trim().lowercase() == m &&
                mo.startsWith(o.optString("model").trim().lowercase()) &&
                o.optString("bayer_phase", pattern.name).equals(pattern.name, ignoreCase = true)
        }?.second
    }
}

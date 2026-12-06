package ch.bojovic.mimizanlab.store

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import ch.bojovic.mimizanlab.engine.BayerPattern
import ch.bojovic.mimizanlab.engine.DevelopSettings
import ch.bojovic.mimizanlab.engine.RawInput
import ch.bojovic.mimizanlab.engine.readCfaDng
import ch.bojovic.mimizanlab.engine.writeCfaDng
import ch.bojovic.mimizanlab.raw.RawMeta
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject

/**
 * Each frame is a CFA DNG in `Pictures/Mimizan Lab`, which is what a
 * plugged-in phone shows. The private directory keeps only the recipe,
 * the thumbnail and the content Uri of that DNG. Nothing here deletes a
 * DNG to stay under a budget: the file is the negative.
 */
class RawCache(private val context: Context) {
    private val dir = File(context.cacheDir, "raw").apply { mkdirs() }
    private val media = MediaStoreWriter(context)

    fun metaFile(name: String) = File(dir, "$name.json")
    /** This frame's recipe, as the developer last left it. */
    fun printFile(name: String) = File(dir, "$name.grade")
    /** The developed preview, already reduced, kept so the roll can show it without developing again. */
    fun thumbFile(name: String) = File(dir, "$name.jpg")

    init {
        // The previous format kept the samples in this directory. Those
        // files are not DNGs and are not opened any more.
        dir.listFiles()?.forEach { f ->
            if (f.extension == "raw" || f.name.endsWith(".tmp")) f.delete()
        }
    }

    /**
     * Write the DNG into the album, then the private index. The frame
     * counts once the album has the file and the index names its Uri.
     */
    fun put(name: String, pixels: ByteArray, meta: RawMeta, print: Print, settings: DevelopSettings) {
        val tmp = File(dir, "$name.dng.tmp")
        try {
            val offsetMin = java.util.TimeZone.getDefault().getOffset(meta.capturedAtEpochMs) / 60_000
            writeCfaDng(tmp.absolutePath, meta.toRawInput(pixels), meta.illuminant.toUShort(), meta.capturedAtEpochMs, offsetMin)
            val bytes = tmp.length()
            val uri = media.importFile(tmp, "$name.dng", MediaStoreWriter.MIME_DNG)
            saveRecipe(name, print, settings)
            writeIndex(name, meta, uri, bytes)
        } finally {
            tmp.delete()
        }
    }

    /** Frames already in the album whose index this install does not have. Needs [Manifest.permission.READ_MEDIA_IMAGES]. */
    fun adoptAlbum() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) return
        val known = knownUris()
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val cols = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.SIZE)
        val sel = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("${Environment.DIRECTORY_PICTURES}/${MediaStoreWriter.ALBUM}%", "MLM_%.dng")
        val cursor = try {
            context.contentResolver.query(collection, cols, sel, args, null)
        } catch (t: Throwable) {
            Log.w(TAG, "album query", t)
            null
        } ?: return
        cursor.use {
            val idCol = it.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = it.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val sizeCol = it.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            while (it.moveToNext()) {
                val uri = ContentUris.withAppendedId(collection, it.getLong(idCol))
                if (uri.toString() in known) continue
                val display = it.getString(nameCol) ?: continue
                val stem = display.removeSuffix(".dng")
                if (metaFile(stem).exists()) continue
                val bytes = if (it.isNull(sizeCol)) 0L else it.getLong(sizeCol)
                runCatching { indexFromFile(stem, uri, bytes) }
                    .onFailure { e -> Log.w(TAG, "adopt $display", e) }
            }
        }
    }

    private fun indexFromFile(name: String, uri: Uri, bytes: Long) {
        val tmp = File(dir, "$name.read.dng")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            } ?: error("cannot open $uri")
            val input = readCfaDng(tmp.absolutePath)
            writeIndex(name, metaFrom(name, input), uri, bytes)
        } finally {
            tmp.delete()
        }
    }

    private fun writeIndex(name: String, meta: RawMeta, uri: Uri, bytes: Long) {
        val o = meta.toJson()
        o.put(URI, uri.toString())
        o.put(BYTES, bytes)
        val tmp = File(dir, "$name.json.tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(metaFile(name))) {
            tmp.delete()
            error("could not store the frame's index")
        }
    }

    /** Overwritten in place: the file is a few numbers and names, and the old ones are no loss. */
    fun saveRecipe(name: String, print: Print, settings: DevelopSettings) {
        printFile(name).writeText(Recipe.toJson(print, settings).toString())
    }

    /**
     * The frame's recipe; null when none was written or the file is damaged.
     * A file with the grade alone takes [standingPeak]; one without the
     * process and filter reads as Mono, Pan.
     */
    fun loadRecipe(name: String, standingPeak: Peak): Pair<Print, DevelopSettings>? {
        val f = printFile(name)
        if (!f.exists()) return null
        return Recipe.fromJson(f.readText(), Prefs.TIME_REACH, Prefs.PEAK, standingPeak, Prefs.LAMP_LIMIT)
    }

    fun has(name: String) = metaFile(name).exists() && dngExists(name)

    /**
     * The metadata alone; null when the frame is not in the album. A `.json`
     * that does not decode is moved aside, so the roll no longer lists a
     * frame it cannot open.
     */
    fun loadMeta(name: String): RawMeta? {
        if (!has(name)) return null
        val f = metaFile(name)
        return try {
            RawMeta.fromJson(JSONObject(f.readText()))
        } catch (t: Throwable) {
            val aside = File(dir, "$name.bad-${System.currentTimeMillis()}.json")
            if (!f.renameTo(aside)) Log.w(TAG, "could not set aside ${f.name}", t)
            else Log.w(TAG, "${f.name} did not decode; set aside as ${aside.name}", t)
            null
        }
    }

    /** The DNG, read back into the buffer the developer takes. */
    fun loadInput(name: String): RawInput? {
        val uri = uriOf(name) ?: return null
        val tmp = File(dir, "$name.read.dng")
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            } ?: return null
            readCfaDng(tmp.absolutePath)
        } catch (t: Throwable) {
            Log.w(TAG, "read $name", t)
            null
        } finally {
            tmp.delete()
        }
    }

    fun saveThumb(name: String, bitmap: Bitmap) {
        val tmp = File(dir, "$name.jpg.tmp")
        tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 55, it) }
        if (!tmp.renameTo(thumbFile(name))) {
            tmp.delete()
            error("could not store the frame's thumbnail")
        }
    }

    fun loadThumb(name: String): Bitmap? {
        val f = thumbFile(name)
        if (!f.exists()) return null
        return BitmapFactory.decodeFile(f.absolutePath)
    }

    fun remove(name: String) {
        uriOf(name)?.let { uri ->
            runCatching { context.contentResolver.delete(uri, null, null) }
                .onFailure { Log.w(TAG, "delete $name", it) }
        }
        metaFile(name).delete()
        printFile(name).delete()
        thumbFile(name).delete()
    }

    fun removeAll() {
        names().forEach { remove(it) }
        dir.listFiles()?.forEach { it.delete() }
    }

    /** Bytes of the DNGs in the album. */
    fun sizeBytes(): Long =
        dir.listFiles { f -> f.extension == "json" }?.sumOf { f ->
            runCatching { JSONObject(f.readText()).optLong(BYTES) }.getOrDefault(0L)
        } ?: 0L

    /** Names of frames whose DNG is still in the album, newest first. */
    fun names(): List<String> =
        dir.listFiles { f -> f.extension == "json" }
            ?.sortedByDescending { it.lastModified() }
            ?.map { it.nameWithoutExtension }
            ?.filter(::has)
            ?: emptyList()

    private fun uriOf(name: String): Uri? {
        val f = metaFile(name)
        if (!f.exists()) return null
        val s = runCatching { JSONObject(f.readText()).optString(URI) }.getOrNull()
        if (s.isNullOrEmpty()) return null
        return Uri.parse(s)
    }

    private fun dngExists(name: String): Boolean {
        val uri = uriOf(name) ?: return false
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun knownUris(): Set<String> =
        dir.listFiles { f -> f.extension == "json" }?.mapNotNull { f ->
            runCatching { JSONObject(f.readText()).optString(URI).ifEmpty { null } }.getOrNull()
        }?.toSet() ?: emptySet()

    private fun metaFrom(name: String, input: RawInput): RawMeta {
        val exp = input.exposure
        return RawMeta(
            make = input.make,
            model = input.model,
            width = input.width.toInt(),
            height = input.height.toInt(),
            cfa = cfaOf(input.pattern),
            blackTile = input.blackTile.toDoubleArray(),
            whiteLevel = input.whiteLevel,
            crop = input.crop?.let { intArrayOf(it.x.toInt(), it.y.toInt(), it.width.toInt(), it.height.toInt()) },
            tiffOrientation = input.orientation.toInt(),
            wbGains = input.wbGains?.toDoubleArray(),
            xyzToCam = input.xyzToCam?.toDoubleArray(),
            iso = exp?.iso?.toInt(),
            exposureNs = exp?.exposureNs?.toLong(),
            fNumber = exp?.fNumber,
            focalMm = exp?.focalMm,
            lens = exp?.lens ?: "",
            cameraId = "",
            capturedAtEpochMs = capturedFromName(name),
            illuminant = if (input.xyzToCam != null) 21 else 0,
        )
    }

    private fun cfaOf(p: BayerPattern): Int = when (p) {
        BayerPattern.RGGB -> 0
        BayerPattern.GRBG -> 1
        BayerPattern.GBRG -> 2
        BayerPattern.BGGR -> 3
    }

    private fun capturedFromName(name: String): Long {
        val body = name.removePrefix("MLM_")
        val date = body.substringBefore("_")
        val time = body.substringAfter("_", "").substringBefore("_")
        if (date.length != 8 || time.length != 6) return 0L
        return runCatching {
            LocalDateTime.parse(date + time, STAMP).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrDefault(0L)
    }

    companion object {
        private const val TAG = "RawCache"
        private const val URI = "dng_uri"
        private const val BYTES = "dng_bytes"
        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
    }
}

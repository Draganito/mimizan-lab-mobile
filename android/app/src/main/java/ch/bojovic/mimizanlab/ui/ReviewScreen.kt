package ch.bojovic.mimizanlab.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ch.bojovic.mimizanlab.engine.Darkroom
import ch.bojovic.mimizanlab.engine.Demosaic
import ch.bojovic.mimizanlab.engine.Filter
import ch.bojovic.mimizanlab.engine.PlateFilters
import ch.bojovic.mimizanlab.engine.Process
import ch.bojovic.mimizanlab.engine.ShotStatus
import ch.bojovic.mimizanlab.store.PeakMode
import ch.bojovic.mimizanlab.store.Prefs
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import org.json.JSONObject

@Composable
fun ReviewScreen(vm: ReviewViewModel, name: String, onBack: () -> Unit) {
    LaunchedEffect(name) { vm.open(name) }
    val s by vm.state.collectAsStateWithLifecycle()
    val darkroom = Darkroom.get(LocalContext.current)
    val shots by darkroom.shots.collectAsStateWithLifecycle()
    val shot = shots.firstOrNull { it.name == name }
    val plateFilters by darkroom.prefs.plateFilters.collectAsStateWithLifecycle()
    val standing by darkroom.prefs.demosaic.collectAsStateWithLifecycle()
    val held by darkroom.current.collectAsStateWithLifecycle()
    // The negative in memory was made one way; the standing reading is the
    // other. The picture stays. Develop again is the offer, not a new pass
    // started by the switch. Compared with the negative, not the shot: the
    // shot's reading is rewritten when the pass is queued, before it exists.
    val made = held?.takeIf { it.name == name }?.settings?.demosaic
    val readingApart = made != null && made != standing
    val redeveloping = shot?.status == ShotStatus.Queued || shot?.status == ShotStatus.Developing
    val full by vm.fullResolution.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showInfo by remember { mutableStateOf(false) }
    var exportMenu by remember { mutableStateOf(false) }
    var frostPx by remember { mutableStateOf(0) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Box(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().height(132.dp).background(
                Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.55f), Color.Transparent)),
            ),
        )
        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleSmall, fontFamily = FontFamily.Monospace)
                val m = shot?.meta
                if (m != null) {
                    Text(
                        "${m.lens} · ${Format.iso(m.iso)} · ${Format.shutter(m.exposureNs)}" +
                            (m.fNumber?.let { String.format(Locale.US, " · f/%.1f", it) } ?: ""),
                        style = MaterialTheme.typography.bodySmall, color = Color.Gray,
                    )
                }
            }
            IconButton(onClick = { showInfo = true }, enabled = s.info != null) { Icon(Icons.Default.Info, contentDescription = "Info") }
            IconButton(
                onClick = { vm.shareIntent()?.let { context.startActivity(Intent.createChooser(it, "Share")) } },
                enabled = s.lastExport != null || shot?.jpegUri != null,
            ) { Icon(Icons.Default.Share, contentDescription = "Share") }
        }

        Box(Modifier.fillMaxSize().zIndex(-1f), contentAlignment = Alignment.Center) {
            val pv = s.preview
            val info = s.info
            when {
                pv != null && info != null -> ZoomableNegative(
                    preview = pv,
                    fullWidth = info.uprightWidth.toInt(),
                    fullHeight = info.uprightHeight.toInt(),
                    detail = s.detail,
                    onVisibleRegion = { x, y, w, h -> vm.requestDetail(x, y, w, h) },
                    onZoomedOut = vm::clearDetail,
                    frostBottomPx = frostPx.toFloat(),
                    modifier = Modifier.fillMaxSize(),
                )
                s.needsDevelop -> DevelopPrompt(shot?.status, onDevelop = { vm.develop() })
                else -> CircularProgressIndicator()
            }
        }
        if (s.busy || s.exporting != null || redeveloping) {
            LinearProgressIndicator(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().padding(top = 64.dp),
            )
        }
        if (s.histogram.isNotEmpty()) {
            Histogram(
                bins = s.histogram,
                rgb = s.histogramRgb,
                modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 72.dp, end = 8.dp).size(width = 128.dp, height = 48.dp),
            )
        }

        if (s.info != null) {
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color(0x38000000))
                    .drawBehind {
                        drawLine(
                            Color.White.copy(alpha = 0.14f),
                            start = Offset(0f, 0.5f),
                            end = Offset(size.width, 0.5f),
                            strokeWidth = 1f,
                        )
                    }
                    .onSizeChanged { frostPx = it.height },
            ) {
                val plate = s.plate
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilterChip(
                        selected = plate == null,
                        onClick = { vm.setProcess(Process.MONO) },
                        label = { Text("Mono") },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Color(0xFF3A3A3A)),
                    )
                    Spacer(Modifier.width(6.dp))
                    FilterChip(
                        selected = plate != null,
                        onClick = { vm.setProcess(Process.PLATE) },
                        label = { Text("Color") },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Color(0xFF4A3A2A)),
                    )
                    Spacer(Modifier.weight(1f))
                    Box {
                        Button(
                            onClick = { exportMenu = true },
                            enabled = s.exporting == null && !redeveloping,
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                        ) {
                            Text(s.exporting?.let { "Saving $it…" } ?: "Export")
                        }
                        DropdownMenu(expanded = exportMenu, onDismissRequest = { exportMenu = false }) {
                            val peak = if (s.print.peak.applied(s.peakMeasured).second > 0.0) ", peak" else ""
                            val rgb = if (plate != null) " ${Format.plateSpace(plate.space)}" else ""
                            // The locked exports stay in the menu: tapping one offers the purchase.
                            val lock: @Composable (() -> Unit)? =
                                if (full) null else ({ Icon(Icons.Filled.Lock, contentDescription = "Full resolution is a purchase") })
                            DropdownMenuItem(
                                text = { Text("JPEG$rgb$peak" + if (full) "" else ", half size") },
                                onClick = { exportMenu = false; vm.exportJpeg() },
                            )
                            DropdownMenuItem(
                                text = { Text("TIFF 16-bit$rgb$peak") },
                                trailingIcon = lock,
                                onClick = { exportMenu = false; vm.exportTiff() },
                            )
                            DropdownMenuItem(
                                text = { Text(if (plate != null) "Negative (linear TIFF, three frames + mask)" else "Negative (linear TIFF + mask)") },
                                trailingIcon = lock,
                                onClick = { exportMenu = false; vm.exportNegative() },
                            )
                        }
                    }
                }
                if (s.info != null && readingApart && made != null) {
                    ReadingOffer(
                        made = made,
                        standing = standing,
                        status = shot?.status,
                        enabled = s.exporting == null && !redeveloping,
                        onDevelop = { vm.develop() },
                    )
                }
                Column(
                    Modifier
                        .heightIn(max = 300.dp)
                        .verticalScroll(rememberScrollState())
                        .navigationBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // The filter row and the strip, with room between them for a thumb.
                    // key(name): the strip's double-tap memory is this frame's alone.
                    key(s.name) {
                        Column(verticalArrangement = Arrangement.spacedBy(FilterStripGap)) {
                            if (plate == null) {
                                MonoFilterStrip(selected = s.filter, onSelect = vm::setFilter)
                            } else {
                                PlateFilterStrip(
                                    selected = plateFilters,
                                    hasMatrix = s.info?.hasColourMatrix ?: false,
                                    onSelect = vm::setPlateFilters,
                                )
                            }
                            PaperStrip(s.print.grade.soft, s.print.grade.hard, plate = plate?.space, onBoth = vm::setGrade)
                            // The plate's two lamps, this print's own.
                            if (plate != null) LampStrip(s.print.lamps.red, s.print.lamps.blue, onBoth = vm::setLamps)
                        }
                    }
                    val peak = s.print.peak
                    PeakRow(peak.mode, PeakMode.entries, onMode = vm::setPeakMode)
                    if (peak.mode == PeakMode.CUSTOM) {
                        val lim = Prefs.PEAK
                        LabeledSlider(
                            label = String.format(Locale.US, "peak σ %.2f", peak.radius),
                            value = peak.radius.toFloat(),
                            onChange = { vm.setPeak(it.toDouble(), peak.amount) },
                            range = lim.radiusMin.toFloat()..lim.radiusMax.toFloat(),
                        )
                        LabeledSlider(
                            label = String.format(Locale.US, "peak ×%.2f", peak.amount),
                            value = peak.amount.toFloat(),
                            onChange = { vm.setPeak(peak.radius, it.toDouble()) },
                            range = 0f..lim.amountMax.toFloat(),
                        )
                    }
                }
            }
        }
    }

    val info = s.info
    if (showInfo && info != null) {
        ModalBottomSheet(onDismissRequest = { showInfo = false }) {
            Text(
                prettyJson(info.json),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
            )
        }
    }

    if (s.unlockRequested) UnlockDialog(darkroom.entitlements) { vm.setUnlockRequested(false) }

    // The store's answer once the dialog is gone (it shows it inline while open).
    val storeMessage by darkroom.entitlements.message.collectAsStateWithLifecycle()
    if (!s.unlockRequested) storeMessage?.let { msg ->
        LaunchedEffect(msg) { delay(3500); darkroom.entitlements.message.value = null }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Text(msg, color = Color.White, modifier = Modifier.padding(bottom = 48.dp).background(Color(0xCC203020)).padding(12.dp))
        }
    }

    s.message?.let { msg ->
        LaunchedEffect(msg) { delay(3500); vm.clearMessage() }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Text(msg, color = Color.White, modifier = Modifier.padding(bottom = 48.dp).background(Color(0xCC203020)).padding(12.dp))
        }
    }
}

/** AMaZE or Separation, the same words as the setting. */
private fun demosaicLabel(d: Demosaic) = if (d == Demosaic.AMAZE) "AMaZE" else "Separation"

/**
 * The open picture was made with the other reading. It stays on screen.
 * The button is the only thing that develops it again; a pass already
 * queued says so and waits.
 */
@Composable
private fun ReadingOffer(
    made: Demosaic,
    standing: Demosaic,
    status: ShotStatus?,
    enabled: Boolean,
    onDevelop: () -> Unit,
) {
        val standingName = demosaicLabel(standing)
        val offer = "This picture was made with ${demosaicLabel(made)}. $standingName is the standing reading. Develop again prints it that way, and this picture stays until then."
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (status) {
                ShotStatus.Queued, ShotStatus.Developing -> Text(
                    "Developing this picture again, with $standingName. This picture stays until that print is ready.",
                    style = MaterialTheme.typography.bodySmall, color = Color.Gray,
                )
                is ShotStatus.Failed -> {
                    Text(offer, style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                    Text(status.message, color = Color(0xFFFF8080))
                }
                else -> Text(offer, style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            }
        if (status != ShotStatus.Queued && status != ShotStatus.Developing) {
            FilledTonalButton(onClick = onDevelop, enabled = enabled) { Text("Develop again") }
        }
    }
}

@Composable
private fun DevelopPrompt(status: ShotStatus?, onDevelop: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (status) {
            ShotStatus.Saving -> { CircularProgressIndicator(); Text("Saving frame…") }
            ShotStatus.Queued -> { CircularProgressIndicator(); Text("Queued") }
            ShotStatus.Developing -> { CircularProgressIndicator(); Text("Developing…") }
            is ShotStatus.Failed -> {
                Text(status.message, color = Color(0xFFFF8080))
                FilledTonalButton(onClick = onDevelop) { Text("Develop") }
            }
            ShotStatus.Cached -> {
                Text("Frame in cache, not developed in this session.", color = Color.Gray)
                FilledTonalButton(onClick = onDevelop) { Text("Develop") }
            }
            else -> {
                Text("The negative is no longer in memory.", color = Color.Gray)
                FilledTonalButton(onClick = onDevelop) { Text("Develop again") }
            }
        }
    }
}

/**
 * Pinch/drag viewer. The preview (<= 2048 px) is the base layer; beyond its
 * resolution the visible window is requested at 1:1 and drawn on top.
 */
@Composable
fun ZoomableNegative(
    preview: Bitmap,
    fullWidth: Int,
    fullHeight: Int,
    detail: Detail?,
    onVisibleRegion: (x: Int, y: Int, w: Int, h: Int) -> Unit,
    onZoomedOut: () -> Unit,
    frostBottomPx: Float = 0f,
    modifier: Modifier = Modifier,
) {
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val img = remember(preview) { preview.asImageBitmap() }
    val detailPaint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    // The blur is set once; the node is only re-recorded per frame.
    val frostNode = remember {
        RenderNode("review-frost").apply { setRenderEffect(RenderEffect.createBlurEffect(24f, 24f, Shader.TileMode.CLAMP)) }
    }
    val frostPaint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }

    // Fit the full picture into the view at scale 1.
    val fit = if (viewSize.width == 0) 1f else min(viewSize.width.toFloat() / fullWidth, viewSize.height.toFloat() / fullHeight)
    val fitW = fullWidth * fit
    val fitH = fullHeight * fit
    val base = Offset((viewSize.width - fitW) / 2f, (viewSize.height - fitH) / 2f)
    val maxScale = max(1f, 2f / fit) // up to 200 % of the sensor pixels

    // screen = offset + s * content; the picture occupies content [base, base + fit size].
    fun clamp(o: Offset, s: Float): Offset {
        val w = fitW * s
        val h = fitH * s
        val x = if (w <= viewSize.width) (viewSize.width - w) / 2f - base.x * s
        else o.x.coerceIn(viewSize.width - w - base.x * s, -base.x * s)
        val y = if (h <= viewSize.height) (viewSize.height - h) / 2f - base.y * s
        else o.y.coerceIn(viewSize.height - h - base.y * s, -base.y * s)
        return Offset(x, y)
    }

    // Screen px per full-res pixel; above 1 the preview is softer than the negative.
    val pxPerFull = fit * scale
    LaunchedEffect(scale, offset, viewSize, fullWidth, fullHeight) {
        if (viewSize.width == 0) return@LaunchedEffect
        val previewPxPerFull = preview.width.toFloat() / fullWidth
        if (pxPerFull <= previewPxPerFull * 1.05f) {
            onZoomedOut()
            return@LaunchedEffect
        }
        // Visible window in full-res coordinates.
        val originX = base.x * scale + offset.x // screen x of picture (0,0)
        val originY = base.y * scale + offset.y
        val x0 = ((0 - originX) / pxPerFull).toInt().coerceIn(0, fullWidth - 1)
        val y0 = ((0 - originY) / pxPerFull).toInt().coerceIn(0, fullHeight - 1)
        val x1 = ((viewSize.width - originX) / pxPerFull).roundToInt().coerceIn(x0 + 1, fullWidth)
        val y1 = ((viewSize.height - originY) / pxPerFull).roundToInt().coerceIn(y0 + 1, fullHeight)
        onVisibleRegion(x0, y0, x1 - x0, y1 - y0)
    }

    Canvas(
        modifier
            .clipToBounds()
            .onSizeChanged { viewSize = it }
            .pointerInput(fullWidth, fullHeight) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val newScale = (scale * zoom).coerceIn(1f, maxScale)
                    // Keep the point under the fingers fixed while zooming.
                    val k = newScale / scale
                    val o = Offset(
                        centroid.x - k * (centroid.x - offset.x) + pan.x,
                        centroid.y - k * (centroid.y - offset.y) + pan.y,
                    )
                    scale = newScale
                    offset = clamp(o, newScale)
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { p ->
                    if (scale > 1.01f) {
                        scale = 1f; offset = Offset.Zero
                    } else {
                        val s = min(maxScale, max(2f, 1f / fit)) // 1:1 on screen, or 2x
                        scale = s
                        offset = clamp(Offset(p.x - s * p.x, p.y - s * p.y), s)
                    }
                })
            },
    ) {
        translate(offset.x, offset.y) {
            scale(scale, pivot = Offset.Zero) {
                drawImage(
                    img,
                    dstOffset = IntOffset(base.x.roundToInt(), base.y.roundToInt()),
                    dstSize = IntSize(fitW.roundToInt(), fitH.roundToInt()),
                    filterQuality = FilterQuality.High,
                )
                if (detail != null) {
                    val d = detail
                    val dx = base.x + d.x * fit
                    val dy = base.y + d.y * fit
                    drawIntoCanvas { c ->
                        c.nativeCanvas.drawBitmap(
                            d.bitmap, null,
                            RectF(dx, dy, dx + d.bitmap.width * fit, dy + d.bitmap.height * fit),
                            detailPaint,
                        )
                    }
                }
            }
        }
        if (frostBottomPx > 1f && size.height > frostBottomPx) {
            // The same picture, blurred, and only the strip under the panel:
            // the panel's light black tint then reads as milky glass.
            drawIntoCanvas { composeCanvas ->
                val nc = composeCanvas.nativeCanvas
                val w = size.width.toInt().coerceAtLeast(1)
                val h = size.height.toInt().coerceAtLeast(1)
                frostNode.setPosition(0, 0, w, h)
                val rec = frostNode.beginRecording()
                rec.save()
                rec.translate(offset.x, offset.y)
                rec.scale(scale, scale)
                rec.drawBitmap(preview, null, RectF(base.x, base.y, base.x + fitW, base.y + fitH), frostPaint)
                if (detail != null) {
                    val d = detail
                    val dx = base.x + d.x * fit
                    val dy = base.y + d.y * fit
                    rec.drawBitmap(
                        d.bitmap, null,
                        RectF(dx, dy, dx + d.bitmap.width * fit, dy + d.bitmap.height * fit),
                        frostPaint,
                    )
                }
                rec.restore()
                frostNode.endRecording()
                nc.save()
                nc.clipRect(0f, size.height - frostBottomPx, size.width, size.height)
                nc.drawRenderNode(frostNode)
                nc.restore()
            }
        }
    }
}

private fun prettyJson(s: String): String = runCatching { JSONObject(s).toString(2) }.getOrDefault(s)

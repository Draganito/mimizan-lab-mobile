package ch.bojovic.mimizanlab.ui

import android.hardware.camera2.CaptureResult
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ch.bojovic.mimizanlab.engine.PlateSpace
import ch.bojovic.mimizanlab.engine.ShotStatus
import ch.bojovic.mimizanlab.engine.coreVersion
import ch.bojovic.mimizanlab.engine.version
import ch.bojovic.mimizanlab.engine.workerThreads
import ch.bojovic.mimizanlab.store.PeakMode
import kotlinx.coroutines.delay

private enum class FinderPanel { Filters, Aids }

@Composable
fun CameraScreen(vm: CameraViewModel, onOpenShot: (String) -> Unit, onOpenRoll: () -> Unit) {
    val stream by vm.stream.collectAsStateWithLifecycle()
    val lens by vm.lens.collectAsStateWithLifecycle()
    val exposure by vm.exposure.collectAsStateWithLifecycle()
    val develop by vm.develop.collectAsStateWithLifecycle()
    val vf by vm.viewfinder.collectAsStateWithLifecycle()
    val histogram by vm.histogram.collectAsStateWithLifecycle()
    val tone by vm.tone.collectAsStateWithLifecycle()
    val shots by vm.darkroom.shots.collectAsStateWithLifecycle()
    val cacheBytes by vm.darkroom.cacheBytes.collectAsStateWithLifecycle()
    val grade by vm.darkroom.prefs.grade.collectAsStateWithLifecycle()
    val lamps by vm.darkroom.prefs.lamps.collectAsStateWithLifecycle()
    val peakMode by vm.darkroom.prefs.peakMode.collectAsStateWithLifecycle()
    val shotMode by vm.darkroom.prefs.shotMode.collectAsStateWithLifecycle()
    val plateSpace by vm.darkroom.prefs.plateSpace.collectAsStateWithLifecycle()
    val demosaic by vm.darkroom.prefs.demosaic.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val pendingReview by vm.pendingReview.collectAsStateWithLifecycle()
    val shooting by vm.shooting.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }
    var confirmDeleteAll by remember { mutableStateOf(false) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }

    var panel by remember { mutableStateOf<FinderPanel?>(null) }
    BackHandler(panel != null && !showSettings) { panel = null }

    // Hand the camera back when the app leaves the foreground.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> vm.resume()
                Lifecycle.Event.ON_PAUSE -> vm.stop()
                else -> Unit
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    val aspect = lens?.let { it.rawSize.height.toFloat() / it.rawSize.width } ?: 0.75f

    LaunchedEffect(pendingReview) {
        val name = pendingReview ?: return@LaunchedEffect
        vm.clearPendingReview()
        onOpenShot(name)
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        MeterBar(
            stream.iso, stream.exposureNs, exposure.manual, lens?.hasManualSensor == true,
            stream.flash.takeIf { lens?.hasFlash == true },
            onSettings = { showSettings = true },
            onExposure = { if (exposure.manual) vm.setAuto() else vm.enterManual() },
            onFlash = vm::cycleFlash,
        )

        // The picture takes the height the line, the grade and the shutter
        // row leave.
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .aspectRatio(aspect)
                    .onSizeChanged { viewSize = it }
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { p -> if (viewSize.width > 0) vm.focusAt(p.x / viewSize.width, p.y / viewSize.height) },
                            onLongPress = { vm.clearFocus() },
                        )
                    },
            ) {
                MonoViewfinder(tone = tone, aspect = aspect, onSurface = vm::onSurface, modifier = Modifier.fillMaxSize())
                if (stream.lens == null && stream.error == null) {
                    CircularProgressIndicator(
                        Modifier.align(Alignment.Center).size(28.dp),
                        color = Color.White,
                        strokeWidth = 2.dp,
                    )
                }
                if (vf.grid) {
                    Canvas(Modifier.matchParentSize()) {
                        val ink = Color.White.copy(alpha = 0.45f)
                        for (x in listOf(size.width / 3f, size.width * 2f / 3f)) {
                            drawLine(ink, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.5f)
                        }
                        for (y in listOf(size.height / 3f, size.height * 2f / 3f)) {
                            drawLine(ink, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.5f)
                        }
                    }
                }

                stream.focusPoint?.let { (fx, fy) ->
                    val d = LocalDensity.current
                    val size = 58.dp
                    val px = with(d) { size.toPx() }
                    val locked = stream.afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        stream.afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                    var hint by remember(fx, fy) { mutableStateOf(true) }
                    LaunchedEffect(fx, fy) { delay(1500); hint = false }
                    Canvas(
                        Modifier.offset { IntOffset((fx * viewSize.width - px / 2).toInt(), (fy * viewSize.height - px / 2).toInt()) }
                            .size(size),
                    ) {
                        val ink = if (locked) Color.White else SettingInk
                        val w = 1.5.dp.toPx()
                        val arm = 13.dp.toPx()
                        for (x in listOf(0f, px)) for (y in listOf(0f, px)) {
                            drawLine(ink, Offset(x, y), Offset(if (x == 0f) arm else px - arm, y), w)
                            drawLine(ink, Offset(x, y), Offset(x, if (y == 0f) arm else px - arm), w)
                        }
                    }
                    if (hint) {
                        Text(
                            "Focus · Meter    Hold to clear",
                            style = MaterialTheme.typography.labelSmall, color = Color.White,
                            modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp)
                                .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(2.dp))
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }

                if (vf.showHistogram) {
                    Histogram(
                        bins = histogram,
                        modifier = Modifier.align(Alignment.BottomStart).padding(10.dp)
                            .size(width = 120.dp, height = 56.dp).clickable { vm.toggleHistogram() },
                    )
                }

                if (stream.capturing) {
                    Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.5f)))
                }

                stream.error?.let {
                    Text(it, color = Color.Red, modifier = Modifier.align(Alignment.Center))
                }
            }
        }

        val l = lens
        FinderBar(
            lensLabel = l?.label, focalLength = l?.equivalentMm,
            canSwitch = !shooting && vm.lenses.size > 1, onLens = vm::nextLens,
            plate = develop.isPlate, filter = develop.filter, plateFilters = develop.plateFilters,
            onProcess = vm::setProcess, filtersOpen = panel == FinderPanel.Filters, aidsOpen = panel == FinderPanel.Aids,
            onFilters = { panel = if (panel == FinderPanel.Filters) null else FinderPanel.Filters },
            onAids = { panel = if (panel == FinderPanel.Aids) null else FinderPanel.Aids },
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            when (panel) {
                FinderPanel.Filters -> FilterBank(
                    develop.isPlate, develop.filter, develop.plateFilters, l?.xyzToCam != null, lamps,
                    vm::setFilter, vm::setPlateFilters, vm::setLamps,
                )
                FinderPanel.Aids -> FinderAids(vf, vm::toggleGrid, vm::toggleHistogram, vm::toggleZebra)
                null -> Unit
            }
            PaperStrip(grade.soft, grade.hard, plate = if (develop.isPlate) develop.plateSpace else null, onBoth = vm::setGrade)
        }

        // The hand's two sliders, only in M. In A the automatics expose and
        // the paper is corrected in the developer, where the stops are real.
        if (exposure.manual && l != null) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                val iso = exposure.iso ?: l.isoRange.lower
                val t = exposure.exposureNs ?: l.exposureRangeNs.lower
                LabeledSlider(
                    label = "ISO $iso",
                    value = Format.isoToSlider(iso, l.isoRange.lower, l.isoRange.upper),
                    onChange = { vm.setManual(Format.sliderToIso(it, l.isoRange.lower, l.isoRange.upper), t) },
                )
                LabeledSlider(
                    label = Format.shutter(t),
                    value = Format.nsToSlider(t, l.exposureRangeNs.lower, minOf(l.exposureRangeNs.upper, 4_000_000_000L)),
                    onChange = { vm.setManual(iso, Format.sliderToNs(it, l.exposureRangeNs.lower, minOf(l.exposureRangeNs.upper, 4_000_000_000L))) },
                )
            }
        }

        val last = shots.firstOrNull()
        ShutterRow(
            last?.thumbnail, last?.status, shots.size,
            canShoot = !shooting && l != null && stream.lens?.key == l.key, shooting = shooting,
            openLast = vm::openLast, capture = vm::capture, openRoll = onOpenRoll,
        )
    }

    if (showSettings) {
        ModalBottomSheet(onDismissRequest = { showSettings = false }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp).padding(bottom = 32.dp)) {
                Text("Development", style = MaterialTheme.typography.titleMedium)
                DemosaicRow(demosaic, vm::setDemosaic)
                Text(
                    "How a new frame is made, and a frame developed again from the roll. Separation is the start: luminance and colour are read apart, with the default bands. AMaZE can be switched on, and it is faster. The grade, the filters and the paper stay either way. A picture already developed stays until it is developed again.",
                    style = MaterialTheme.typography.bodySmall, color = Color.Gray,
                )
                Text(
                    "The standing paper is under the finder. The slider is the grade: hard light against soft, in stops; zero is the paper's grade 2, left is softer, right harder. The strip is the exposure: left prints darker, right lighter, a double tap is the base print. The finder, the automatic JPEG and a new frame start there. In the developer the grade is the picture's own and stays with it. In Color the two bars under the strip are the red and the blue lamp of the print: a drag gives that colour more light or less, a double tap is zero. They stand like the paper, and in the developer they are the picture's own.",
                    style = MaterialTheme.typography.bodySmall, color = Color.Gray,
                )
                PeakRow(peakMode, PeakMode.STANDING, onMode = vm::setPeakMode)
                Text(
                    "The standing Peak: the automatic JPEG, and where a new frame starts. Auto measures each negative. A hand pair is set in the developer and stays with that picture. The viewfinder does not follow Peak.",
                    style = MaterialTheme.typography.bodySmall, color = Color.Gray,
                )
                ShotRow(shotMode, vm::setShotMode)
                Text(
                    "JPEG writes the picture and stays here. Developer opens it. Raw keeps the frame for later, and the picture waits for Export.",
                    style = MaterialTheme.typography.bodySmall, color = Color.Gray,
                )
                Spacer(Modifier.height(8.dp))
                Text("Color space", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (sp in PlateSpace.entries) {
                        FilterChip(
                            selected = sp == plateSpace,
                            onClick = { vm.setPlateSpace(sp) },
                            label = { Text(Format.plateSpace(sp)) },
                            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Color(0xFF3A3A3A)),
                        )
                    }
                }
                if (vm.darkroom.entitlements.storeBound) {
                    Spacer(Modifier.height(16.dp))
                    Text("Full resolution", style = MaterialTheme.typography.titleMedium)
                    UnlockSection(vm.darkroom.entitlements)
                }
                Spacer(Modifier.height(16.dp))
                Text("Storage", style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Raw frames in Pictures/Mimizan Lab: ${shots.size} · ${Format.bytes(cacheBytes)}")
                        Text("Pictures in the gallery are not touched.", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                    }
                    val rollBusy = shots.any {
                        it.status == ShotStatus.Saving || it.status == ShotStatus.Queued || it.status == ShotStatus.Developing
                    }
                    TextButton(
                        onClick = { confirmDeleteAll = true },
                        enabled = shots.isNotEmpty() && !rollBusy,
                    ) { Text("Delete all") }
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    "engine ${version()} · core ${coreVersion()} · ${workerThreads()} threads",
                    style = MaterialTheme.typography.bodySmall, color = Color.Gray,
                )
                Text(
                    "GPL-3.0 or any later version. Copyright (C) 2026 Dragan Bojovic. The license text is shipped in this app.",
                    style = MaterialTheme.typography.bodySmall, color = Color.Gray,
                )
            }
        }
    }

    if (confirmDeleteAll) {
        AlertDialog(
            onDismissRequest = { confirmDeleteAll = false },
            title = { Text("Delete all ${shots.size} frames?") },
            text = { Text("Deletes every DNG in Pictures/Mimizan Lab (${Format.bytes(cacheBytes)}). Exported JPEGs and TIFFs stay.") },
            confirmButton = { TextButton(onClick = { vm.darkroom.deleteAll(); confirmDeleteAll = false }) { Text("Delete all") } },
            dismissButton = { TextButton(onClick = { confirmDeleteAll = false }) { Text("Cancel") } },
        )
    }

    message?.let { msg ->
        LaunchedEffect(msg) { delay(4000); vm.clearMessage() }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Text(
                msg,
                color = Color.White,
                modifier = Modifier.padding(bottom = 120.dp).background(Color(0xCC402020), RoundedCornerShape(8.dp)).padding(12.dp),
            )
        }
    }
}

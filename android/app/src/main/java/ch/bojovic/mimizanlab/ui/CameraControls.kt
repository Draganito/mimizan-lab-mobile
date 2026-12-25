package ch.bojovic.mimizanlab.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CenterFocusWeak
import androidx.compose.material.icons.outlined.FlashAuto
import androidx.compose.material.icons.outlined.FlashOff
import androidx.compose.material.icons.outlined.FlashOn
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ch.bojovic.mimizanlab.camera.FlashMode
import ch.bojovic.mimizanlab.engine.Filter
import ch.bojovic.mimizanlab.engine.PlateFilters
import ch.bojovic.mimizanlab.engine.Process
import ch.bojovic.mimizanlab.engine.ShotStatus
import ch.bojovic.mimizanlab.store.Lamps

private val Silver = Color(0xFFBDBDBD)

@Composable
internal fun MeterBar(
    iso: Int?, time: Long?, manual: Boolean, canSetExposure: Boolean, flash: FlashMode?,
    onSettings: () -> Unit, onExposure: () -> Unit, onFlash: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onSettings) { Icon(Icons.Outlined.Settings, "Settings", Modifier.size(21.dp), tint = Color.White) }
        Row(
            Modifier.weight(1f).height(48.dp).clickable(enabled = canSetExposure, role = Role.Button, onClick = onExposure),
            horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (manual) "M" else "A", color = if (manual) SettingInk else Color.White,
                fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Box(Modifier.width(1.dp).height(13.dp).background(Color(0xFF444444)))
            Text(Format.exposureLine(iso, time), color = Color.White, fontSize = 14.sp,
                fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false,
                style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"))
        }
        Box(Modifier.size(48.dp)) {
            if (flash != null) {
                IconButton(onClick = onFlash) {
                    val icon = when (flash) {
                        FlashMode.Off -> Icons.Outlined.FlashOff
                        FlashMode.Auto -> Icons.Outlined.FlashAuto
                        FlashMode.On -> Icons.Outlined.FlashOn
                    }
                    Icon(icon, "Flash: $flash", Modifier.size(21.dp), tint = if (flash == FlashMode.Off) Silver else Color.White)
                }
            }
        }
    }
}

@Composable
internal fun FinderBar(
    lensLabel: String?, focalLength: Int?, canSwitch: Boolean, onLens: () -> Unit,
    plate: Boolean, filter: Filter, plateFilters: PlateFilters, onProcess: (Process) -> Unit,
    filtersOpen: Boolean, aidsOpen: Boolean, onFilters: () -> Unit, onAids: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(56.dp, 48.dp)
                .semantics { contentDescription = lensLabel ?: "Lens" }
                .clickable(enabled = canSwitch, role = Role.Button, onClickLabel = "Next lens", onClick = onLens),
            contentAlignment = Alignment.Center,
        ) {
            Text(focalLength?.let { "$it mm" } ?: "—", color = Color.White, fontSize = 13.sp,
                fontWeight = FontWeight.Medium, maxLines = 1)
        }
        ProcessBar(plate, filter, plateFilters, filtersOpen, onProcess, onFilters, Modifier.weight(1f))
        Box(Modifier.width(56.dp), contentAlignment = Alignment.CenterEnd) {
            IconButton(onClick = onAids) {
                Icon(Icons.Outlined.CenterFocusWeak, if (aidsOpen) "Close finder aids" else "Finder aids",
                    Modifier.size(23.dp), tint = if (aidsOpen) SettingInk else Color.White)
            }
        }
    }
}

/** Same two targets in the finder and developer. The process is a direct
 * switch, the name beside it discloses the entire bank for scrubbing. */
@Composable
internal fun ProcessBar(
    plate: Boolean, filter: Filter, plateFilters: PlateFilters, expanded: Boolean,
    onProcess: (Process) -> Unit, onFilters: () -> Unit, modifier: Modifier = Modifier,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Row(
            Modifier.height(48.dp).clickable(role = Role.Button, onClickLabel = "Switch process") {
                onProcess(if (plate) Process.MONO else Process.PLATE)
            }.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(Modifier.size(6.dp).background(SettingInk, CircleShape))
            Text(if (plate) "COLOR" else "MONO", fontWeight = FontWeight.Bold, fontSize = 12.sp,
                color = Color.White, letterSpacing = 1.sp, maxLines = 1)
        }
        Text("/", color = Color(0xFF686868), fontSize = 13.sp)
        Row(
            Modifier.height(48.dp).clickable(role = Role.Button, onClick = onFilters).padding(start = 9.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(if (plate) Format.plateFilters(plateFilters) else Format.filterShort(filter),
                modifier = Modifier.weight(1f, fill = false), overflow = TextOverflow.Ellipsis, maxLines = 1,
                fontSize = 14.sp, fontWeight = FontWeight.Medium, color = if (plate) Color.White else filterInk(filter))
            Icon(if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                if (expanded) "Close filters" else "Open filters", Modifier.size(16.dp), tint = Silver)
        }
    }
}

@Composable
internal fun FilterBank(
    plate: Boolean, filter: Filter, plateFilters: PlateFilters, hasMatrix: Boolean, lamps: Lamps,
    onFilter: (Filter) -> Unit, onPlateFilters: (PlateFilters) -> Unit, onLamps: (Double, Double) -> Unit,
) {
    Column(Modifier.padding(top = 4.dp, bottom = FilterStripGap), verticalArrangement = Arrangement.spacedBy(FilterStripGap)) {
        if (plate) {
            PlateFilterStrip(plateFilters, hasMatrix, onPlateFilters)
            LampStrip(lamps.red, lamps.blue, onLamps)
        } else {
            MonoFilterStrip(filter, onFilter)
        }
    }
}

@Composable
internal fun FinderAids(
    vf: ViewfinderSettings, onGrid: () -> Unit, onHistogram: () -> Unit, onZebra: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        Aid("Grid", vf.grid, onGrid)
        Aid("Histogram", vf.showHistogram, onHistogram)
        Aid("Zebra", vf.zebra, onZebra)
    }
}

@Composable
private fun Aid(label: String, on: Boolean, toggle: () -> Unit) {
    Box(
        Modifier.widthIn(min = 72.dp).height(48.dp).toggleable(on, role = Role.Switch) { toggle() },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = if (on) Color.White else Silver)
        if (on) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).size(16.dp, 2.dp).background(SettingInk))
    }
}

@Composable
internal fun ShutterRow(
    thumbnail: Bitmap?, status: ShotStatus?, count: Int, canShoot: Boolean, shooting: Boolean,
    openLast: () -> Unit, capture: () -> Unit, openRoll: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
    ) {
        val shape = RoundedCornerShape(3.dp)
        Box(
            Modifier.size(52.dp).clip(shape).background(Color(0xFF141414)).border(1.dp, Color(0xFF353535), shape)
                .semantics { contentDescription = "Last shot" }
                .clickable(enabled = shooting || status != null, role = Role.Button, onClick = openLast),
            contentAlignment = Alignment.Center,
        ) {
            if (!shooting && thumbnail != null) {
                Image(thumbnail.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
            when {
                shooting || status == ShotStatus.Saving || status == ShotStatus.Queued || status == ShotStatus.Developing ->
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Color.White)
                status is ShotStatus.Failed -> Text("!", color = SettingInk, fontWeight = FontWeight.Bold)
                status == ShotStatus.Cached && thumbnail == null -> Text("RAW", fontSize = 11.sp, color = Silver)
            }
        }
        ShutterButton(enabled = canShoot, onClick = capture)
        Column(
            Modifier.size(52.dp).semantics { contentDescription = "Roll" }.clickable(enabled = !shooting, role = Role.Button, onClick = openRoll),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
            Canvas(Modifier.size(21.dp)) {
                val side = 9.dp.toPx()
                for (x in listOf(0f, size.width - side)) for (y in listOf(0f, size.height - side)) {
                    drawRect(Color.White, Offset(x, y), androidx.compose.ui.geometry.Size(side, side),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(1.4.dp.toPx()))
                }
            }
            Text("$count", fontSize = 12.sp, lineHeight = 14.sp, color = Silver, maxLines = 1)
        }
    }
}

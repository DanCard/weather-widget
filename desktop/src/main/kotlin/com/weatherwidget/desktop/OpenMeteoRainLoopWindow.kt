package com.weatherwidget.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.rememberWindowState
import com.weatherwidget.desktop.theme.WeatherDarkColorScheme
import com.weatherwidget.desktop.theme.WeatherTypography
import com.weatherwidget.shared.rainmap.BaseMap
import com.weatherwidget.shared.rainmap.RainGrid
import com.weatherwidget.shared.rainmap.RainGridRaster
import com.weatherwidget.shared.rainmap.RainGridRepository
import com.weatherwidget.shared.rainmap.RainLayer
import com.weatherwidget.shared.rainmap.RainLoopSpeed
import com.weatherwidget.shared.rainmap.RainLoopTime
import com.weatherwidget.shared.rainmap.RainMapFormatting
import com.weatherwidget.shared.rainmap.RainMapSession
import com.weatherwidget.shared.rainmap.RainMapStyle
import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The precipitation pill's global rain map loop: thin desktop shell over `:shared` [RainMapSession],
 * [RainMapFormatting], and [RainMapStyle]. Android twin: `OpenMeteoRainLoopActivity`.
 */
@Composable
internal fun OpenMeteoRainLoopWindow(
    /** This window's panel/taskbar icon ([rememberWindowGlyphIcon]). */
    icon: Painter?,
    config: DesktopConfig,
    httpClient: HttpClient,
    onClose: () -> Unit,
    onSpeedChosen: (Float) -> Unit = {},
) {
    Window(
        onCloseRequest = onClose,
        state = rememberWindowState(width = 760.dp, height = 900.dp),
        title = "Rain Map · Open-Meteo",
        icon = icon,
    ) {
        MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
            Surface(modifier = Modifier.fillMaxSize(), color = Color(RainMapStyle.BACKGROUND_ARGB)) {
                OpenMeteoRainLoopContent(config, httpClient, onSpeedChosen)
            }
        }
    }
}

@Composable
internal fun OpenMeteoRainLoopContent(
    config: DesktopConfig,
    httpClient: HttpClient,
    onSpeedChosen: (Float) -> Unit = {},
    repoOverride: RainGridRepository? = null,
) {
    val place = shortPlace(config.label) ?: "Current location"
    val useInches = RainMapFormatting.useInches()
    val repo = remember(httpClient, repoOverride) {
        repoOverride ?: RainGridRepository(httpClient, File(System.getProperty("user.home"), ".cache/weather-widget/rain_grid"))
    }
    val session = remember(repo) {
        RainMapSession(repo = repo, initialSecondsPerHour = config.rainMapSecondsPerHour)
    }
    val state by session.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(config.lat, config.lon) {
        session.load(config.lat, config.lon)
    }

    LaunchedEffect(state.playing, state.grid) {
        if (!state.playing || state.grid == null) return@LaunchedEffect
        while (isActive) {
            delay(RainMapSession.TICK_MS)
            session.advanceTick()
        }
    }

    val statusText = when {
        state.error != null -> state.error!!.englishText() + " Click to retry."
        state.grid != null -> "Map: Open-Meteo · fetched " + RainLoopTime.formatShortClock(
            state.grid!!.fetchedAtMs,
            locale = Locale.US,
            use24HourClock = false,
        )
        else -> "Loading forecast…"
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().background(Color(RainMapStyle.SURFACE_ARGB)).padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text("📍 $place", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Text(
                statusText,
                color = if (state.error != null) Color(RainMapStyle.ERROR_TEXT_ARGB) else Color(RainMapStyle.MUTED_TEXT_ARGB),
                fontSize = 12.sp,
                modifier = if (state.error != null) {
                    Modifier.clickable { scope.launch { session.load(config.lat, config.lon) } }
                } else {
                    Modifier
                },
            )
        }

        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((l, label) in listOf(RainLayer.AMOUNT to "Amount", RainLayer.CHANCE to "Chance", RainLayer.TOTAL to "Total")) {
                Button(
                    onClick = { session.selectLayer(l) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(if (state.layer == l) RainMapStyle.BUTTON_ACTIVE_ARGB else RainMapStyle.BUTTON_IDLE_ARGB),
                    ),
                ) { Text(label, color = Color.White) }
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = { scope.launch { session.toggleZoom(config.lat, config.lon) } },
                colors = ButtonDefaults.buttonColors(containerColor = Color(RainMapStyle.BUTTON_IDLE_ARGB)),
            ) { Text(if (state.detail) "Zoom out" else "Zoom in", color = Color.White) }
        }

        val g = state.grid
        if (g != null) {
            val readout = RainMapFormatting.readout(g, state.layer, state.pos, useInches = useInches)
            Text(
                "Valid: ${readout.validTimeText}",
                color = Color(RainMapStyle.ACCENT_ARGB),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            Text(
                RainMapFormatting.englishHereText(readout),
                color = Color.White,
                fontSize = 14.sp,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }

        Box(Modifier.weight(1f).fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
            if (g != null) {
                RainMapCanvas(g, state.layer, state.pos, place, Modifier.fillMaxSize().aspectRatio(1f, matchHeightConstraintsFirst = true))
            }
            if (state.loading) {
                CircularProgressIndicator()
            }
        }

        val legend = remember(state.layer, useInches) { RainMapFormatting.legend(state.layer, useInches) }
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            for (swatch in legend.swatches) {
                Text(
                    " ${swatch.label} ",
                    color = Color(RainMapStyle.LEGEND_TEXT_ARGB),
                    fontSize = 11.sp,
                    modifier = Modifier.background(Color(swatch.argb)),
                )
                Spacer(Modifier.width(4.dp))
            }
            val unitLabel = RainMapFormatting.englishUnit(legend.unit)
            if (unitLabel.isNotEmpty()) {
                Text(unitLabel, color = Color(RainMapStyle.MUTED_TEXT_ARGB), fontSize = 11.sp)
            }
        }

        Column(Modifier.fillMaxWidth().background(Color(RainMapStyle.SURFACE_ARGB)).padding(12.dp)) {
            val last = state.maxPos.coerceAtLeast(1.0).toFloat()
            Slider(
                value = state.pos.toFloat().coerceIn(0f, last),
                onValueChange = { session.seekTo(it.toDouble()) },
                valueRange = 0f..last,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { session.togglePlay() }) { Text(if (state.playing) "⏸ Pause" else "▶ Play") }
                Spacer(Modifier.width(8.dp))
                Button(onClick = { session.jumpToNow() }) { Text("Now") }
                Spacer(Modifier.width(16.dp))
                // Speed: slow 🐢 left, fast 🐇 right; live while dragging, saved when let go.
                Text("🐢", fontSize = 16.sp)
                Slider(
                    value = RainLoopSpeed.fractionOf(state.secondsPerHour),
                    onValueChange = { session.setSpeed(RainLoopSpeed.secondsAt(it)) },
                    onValueChangeFinished = { onSpeedChosen(session.state.value.secondsPerHour) },
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                )
                Text("🐇", fontSize = 16.sp)
                Text(
                    "${RainLoopSpeed.formatSeconds(state.secondsPerHour)} s/h",
                    color = Color(RainMapStyle.ACCENT_ARGB),
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.widthIn(min = 56.dp).padding(start = 8.dp),
                )
            }
        }
    }
}

/**
 * "860, Avery Drive, Mountain View, …" → "860 Avery Drive": Nominatim puts the house number in its
 * own comma part, so the first part alone printed just "860" beside the pin.
 */
internal fun shortPlace(label: String): String? {
    val parts = label.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    val first = parts.firstOrNull() ?: return null
    return if (first.none { it.isLetter() } && parts.size > 1) "$first ${parts[1]}" else first
}

/** Base map, the rain raster scaled up with bilinear filtering, and the pin at the centre. */
@Composable
private fun RainMapCanvas(grid: RainGrid, layer: RainLayer, pos: Double, place: String, modifier: Modifier) {
    val lines = remember(grid) { BaseMap.linesFor(grid) }
    val size = RainGridRaster.DEFAULT_SIZE_PX
    val pixels = remember { IntArray(size * size) }
    val image = argbImageBitmap(RainGridRaster.render(grid, layer, pos, size, size, pixels), size, size)
    val textMeasurer = androidx.compose.ui.text.rememberTextMeasurer()
    // Compose does not clip a Canvas to its bounds: without this, coastlines ran past the map square.
    Canvas(modifier.clipToBounds()) {
        drawRect(Color(RainMapStyle.MAP_LAND_ARGB))
        for (line in lines) {
            val path = Path()
            for (k in line.lats.indices) {
                val x = BaseMap.x(grid, line.lons[k], this.size.width)
                val y = BaseMap.y(grid, line.lats[k], this.size.height)
                if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            val style = RainMapStyle.lineStyle(line.kind)
            drawPath(path, Color(style.argb), style = Stroke(width = style.widthDp.dp.toPx()))
        }
        drawImage(
            image,
            dstSize = IntSize(this.size.width.roundToInt(), this.size.height.roundToInt()),
            dstOffset = IntOffset.Zero,
            filterQuality = FilterQuality.Low,
        )
        val c = Offset(this.size.width / 2f, this.size.height / 2f)
        drawCircle(Color(RainMapStyle.PIN_OUTER_ARGB), RainMapStyle.PIN_OUTER_RADIUS_DP.dp.toPx(), c)
        drawCircle(Color(RainMapStyle.PIN_INNER_ARGB), RainMapStyle.PIN_INNER_RADIUS_DP.dp.toPx(), c)
        drawText(
            textMeasurer, place, topLeft = Offset(c.x + 10.dp.toPx(), c.y - 9.dp.toPx()),
            style = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold),
        )
    }
}

/** ARGB ints → a Skia image (BGRA bytes on little-endian N32). Also the radar window's frames. */
internal fun argbImageBitmap(argb: IntArray, width: Int, height: Int): ImageBitmap {
    val bytes = ByteArray(argb.size * 4)
    for (i in argb.indices) {
        val p = argb[i]
        bytes[i * 4] = (p and 0xFF).toByte()
        bytes[i * 4 + 1] = (p ushr 8 and 0xFF).toByte()
        bytes[i * 4 + 2] = (p ushr 16 and 0xFF).toByte()
        bytes[i * 4 + 3] = (p ushr 24 and 0xFF).toByte()
    }
    return Image.makeRaster(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL), bytes, width * 4)
        .toComposeImageBitmap()
}

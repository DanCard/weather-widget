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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import com.weatherwidget.shared.rainmap.HrrrForecastRepository
import com.weatherwidget.shared.rainmap.HrrrLoop
import com.weatherwidget.shared.rainmap.HrrrProduct
import com.weatherwidget.shared.rainmap.RainGrid
import com.weatherwidget.shared.rainmap.RainGridRaster
import com.weatherwidget.shared.rainmap.RainGridRepository
import com.weatherwidget.shared.rainmap.RainLayer
import com.weatherwidget.shared.rainmap.RainLoopSpeed
import com.weatherwidget.shared.rainmap.RainLoopTime
import com.weatherwidget.shared.rainmap.RainMapFormatting
import com.weatherwidget.shared.rainmap.RainMapSession
import com.weatherwidget.shared.rainmap.RainMapSource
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
 * The precipitation pill's unified rain map loop (HRRR 3 km in CONUS + Open-Meteo 48 h global):
 * thin desktop shell over `:shared` [RainMapSession], [RainMapFormatting], and [RainMapStyle].
 * Android twin: `OpenMeteoRainLoopActivity`.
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
    var activeTitle by remember { mutableStateOf("Rain Map") }
    Window(
        onCloseRequest = onClose,
        state = rememberWindowState(width = 760.dp, height = 900.dp),
        title = activeTitle,
        icon = icon,
    ) {
        MaterialTheme(colorScheme = WeatherDarkColorScheme, typography = WeatherTypography) {
            Surface(modifier = Modifier.fillMaxSize(), color = Color(RainMapStyle.BACKGROUND_ARGB)) {
                OpenMeteoRainLoopContent(
                    config = config,
                    httpClient = httpClient,
                    onSpeedChosen = onSpeedChosen,
                    onTitleChanged = { activeTitle = it },
                )
            }
        }
    }
}

@Composable
internal fun OpenMeteoRainLoopContent(
    config: DesktopConfig,
    httpClient: HttpClient,
    onSpeedChosen: (Float) -> Unit = {},
    onTitleChanged: (String) -> Unit = {},
    repoOverride: RainGridRepository? = null,
    hrrrRepoOverride: HrrrForecastRepository? = null,
    hrrrDisabled: Boolean = false,
) {
    val place = shortPlace(config.label) ?: "Current location"
    val useInches = RainMapFormatting.useInches()
    val repo = remember(httpClient, repoOverride) {
        repoOverride ?: RainGridRepository(httpClient, File(System.getProperty("user.home"), ".cache/weather-widget/rain_grid"))
    }
    val hrrrRepo = remember(httpClient, hrrrRepoOverride, hrrrDisabled) {
        when {
            hrrrDisabled -> null
            hrrrRepoOverride != null -> hrrrRepoOverride
            else -> HrrrForecastRepository(httpClient, File(System.getProperty("user.home"), ".cache/weather-widget/hrrr"), ImageIoRadarDecoder)
        }
    }
    val session = remember(repo, hrrrRepo) {
        RainMapSession(repo = repo, hrrrRepo = hrrrRepo, initialSecondsPerHour = config.rainMapSecondsPerHour)
    }
    val state by session.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(state.source) {
        onTitleChanged(
            when (state.source) {
                RainMapSource.HRRR -> "Rain Map · HRRR 3 km"
                RainMapSource.OPEN_METEO -> "Rain Map · Open-Meteo"
            },
        )
    }

    LaunchedEffect(config.lat, config.lon) {
        session.load(config.lat, config.lon)
    }

    LaunchedEffect(state.playing, state.hasActiveContent) {
        if (!state.playing || !state.hasActiveContent) return@LaunchedEffect
        while (isActive) {
            delay(RainMapSession.TICK_MS)
            session.advanceTick()
        }
    }

    val isHrrr = state.source == RainMapSource.HRRR
    val statusText = when {
        state.error != null -> state.error!!.englishText() + " Click to retry."
        isHrrr && state.hrrrLoop != null -> "Map: HRRR 3 km · run " + RainLoopTime.formatShortClock(
            state.hrrrLoop!!.runInitMs,
            locale = Locale.US,
            use24HourClock = false,
        )
        !isHrrr && state.grid != null -> "Map: Open-Meteo · fetched " + RainLoopTime.formatShortClock(
            state.grid!!.fetchedAtMs,
            locale = Locale.US,
            use24HourClock = false,
        )
        else -> "Loading forecast…"
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().background(Color(RainMapStyle.SURFACE_ARGB)).padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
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
            if (state.error != null && isHrrr) {
                Button(
                    onClick = { scope.launch { session.selectSource(config.lat, config.lon, RainMapSource.OPEN_METEO) } },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(RainMapStyle.BUTTON_ACTIVE_ARGB)),
                ) { Text("Use Open-Meteo", color = Color.White) }
            }
        }

        if (state.hrrrAvailable) {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for ((src, label) in listOf(RainMapSource.HRRR to "HRRR 3km", RainMapSource.OPEN_METEO to "Open-Meteo")) {
                    Button(
                        onClick = { scope.launch { session.selectSource(config.lat, config.lon, src) } },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(if (state.source == src) RainMapStyle.BUTTON_ACTIVE_ARGB else RainMapStyle.BUTTON_IDLE_ARGB),
                        ),
                    ) { Text(label, color = Color.White) }
                }
            }
        }

        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            key(isHrrr) {
                if (isHrrr) {
                    for ((prod, label) in listOf(HrrrProduct.RADAR to "Radar", HrrrProduct.PRECIP_TYPE to "Type")) {
                        key(prod) {
                            Button(
                                onClick = { scope.launch { session.selectHrrrProduct(config.lat, config.lon, prod) } },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(if (state.hrrrProduct == prod) RainMapStyle.BUTTON_ACTIVE_ARGB else RainMapStyle.BUTTON_IDLE_ARGB),
                                ),
                            ) { Text(label, color = Color.White) }
                        }
                    }
                } else {
                    for ((l, label) in listOf(RainLayer.AMOUNT to "Amount", RainLayer.CHANCE to "Chance", RainLayer.TOTAL to "Total")) {
                        key(l) {
                            Button(
                                onClick = { session.selectLayer(l) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(if (state.layer == l) RainMapStyle.BUTTON_ACTIVE_ARGB else RainMapStyle.BUTTON_IDLE_ARGB),
                                ),
                            ) { Text(label, color = Color.White) }
                        }
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = { scope.launch { session.toggleZoom(config.lat, config.lon) } },
                colors = ButtonDefaults.buttonColors(containerColor = Color(RainMapStyle.BUTTON_IDLE_ARGB)),
            ) { Text(if (state.detail) "Zoom out" else "Zoom in", color = Color.White) }
        }

        if (isHrrr) {
            val loop = state.hrrrLoop
            if (loop != null && loop.frames.isNotEmpty()) {
                val readout = RainMapFormatting.hrrrReadout(loop, state.hrrrFrameIndex)
                Text(
                    "Valid: ${readout.validTimeText}",
                    color = Color(RainMapStyle.ACCENT_ARGB),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Text(
                    RainMapFormatting.englishHrrrHereText(readout),
                    color = Color.White,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        } else {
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
        }

        Box(Modifier.weight(1f).fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
            if (isHrrr) {
                val loop = state.hrrrLoop
                if (loop != null && loop.frames.isNotEmpty()) {
                    HrrrMapCanvas(loop, state.hrrrFrameIndex, place, Modifier.fillMaxSize().aspectRatio(1f, matchHeightConstraintsFirst = true))
                }
            } else {
                val g = state.grid
                if (g != null) {
                    RainMapCanvas(g, state.layer, state.pos, place, Modifier.fillMaxSize().aspectRatio(1f, matchHeightConstraintsFirst = true))
                }
            }
            if (state.loading) {
                CircularProgressIndicator()
            }
        }

        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            key(isHrrr) {
                if (isHrrr) {
                    val swatches = remember(state.hrrrProduct) { RainMapFormatting.hrrrLegend(state.hrrrProduct) }
                    for (swatch in swatches) {
                        key(swatch.kind) {
                            Text(
                                " ${RainMapFormatting.englishHrrrSwatchLabel(swatch.kind)} ",
                                color = Color(RainMapStyle.LEGEND_TEXT_ARGB),
                                fontSize = 11.sp,
                                modifier = Modifier.background(Color(swatch.argb)),
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                    }
                } else {
                    val legend = remember(state.layer, useInches) { RainMapFormatting.legend(state.layer, useInches) }
                    for (swatch in legend.swatches) {
                        key(swatch.label) {
                            Text(
                                " ${swatch.label} ",
                                color = Color(RainMapStyle.LEGEND_TEXT_ARGB),
                                fontSize = 11.sp,
                                modifier = Modifier.background(Color(swatch.argb)),
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                    }
                    val unitLabel = RainMapFormatting.englishUnit(legend.unit)
                    if (unitLabel.isNotEmpty()) {
                        Text(unitLabel, color = Color(RainMapStyle.MUTED_TEXT_ARGB), fontSize = 11.sp)
                    }
                }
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

/** HRRR 3 km frame underneath base-map coastlines/borders + pin at centre. */
@Composable
private fun HrrrMapCanvas(loop: HrrrLoop, frameIndex: Int, place: String, modifier: Modifier) {
    val lines = remember(loop.box) { BaseMap.linesIn(loop.box.minLat, loop.box.maxLat, loop.box.minLon, loop.box.maxLon) }
    val bitmaps = remember(loop) { loop.frames.map { argbImageBitmap(it.image.pixels, it.image.width, it.image.height) } }
    val bitmap = bitmaps[frameIndex.coerceIn(0, bitmaps.lastIndex)]
    val textMeasurer = androidx.compose.ui.text.rememberTextMeasurer()
    Canvas(modifier.clipToBounds()) {
        drawRect(Color(RainMapStyle.MAP_LAND_ARGB))
        drawImage(
            bitmap,
            dstSize = IntSize(this.size.width.roundToInt(), this.size.height.roundToInt()),
            dstOffset = IntOffset.Zero,
            filterQuality = FilterQuality.Low,
        )
        for (line in lines) {
            val path = Path()
            for (k in line.lats.indices) {
                val x = loop.box.x(line.lons[k], this.size.width)
                val y = loop.box.y(line.lats[k], this.size.height)
                if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            val style = RainMapStyle.lineStyle(line.kind)
            drawPath(path, Color(style.argb), style = Stroke(width = style.widthDp.dp.toPx()))
        }
        val c = Offset(this.size.width / 2f, this.size.height / 2f)
        drawCircle(Color(RainMapStyle.PIN_OUTER_ARGB), RainMapStyle.PIN_OUTER_RADIUS_DP.dp.toPx(), c)
        drawCircle(Color(RainMapStyle.PIN_INNER_ARGB), RainMapStyle.PIN_INNER_RADIUS_DP.dp.toPx(), c)
        drawText(
            textMeasurer, place, topLeft = Offset(c.x + 10.dp.toPx(), c.y - 9.dp.toPx()),
            style = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold),
        )
    }
}

/** Base map, the Open-Meteo rain raster scaled up with bilinear filtering, and the pin at centre. */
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

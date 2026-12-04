package com.weatherwidget.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.weatherwidget.shared.radar.RadarBox
import com.weatherwidget.shared.rainmap.BaseMap
import com.weatherwidget.shared.rainmap.HrrrLoop
import com.weatherwidget.shared.rainmap.RainGrid
import com.weatherwidget.shared.rainmap.RainGridRaster
import com.weatherwidget.shared.rainmap.RainLayer
import com.weatherwidget.shared.rainmap.RainMapStyle

/**
 * The unified rain map canvas: renders either an Open-Meteo [RainGrid] raster or a 3 km HRRR
 * simulated radar [HrrrLoop] frame over the shared offline [BaseMap], plus the site pin.
 *
 * Reuses one pixel/bitmap buffer per mode so animation ticks allocate nothing.
 */
class RainMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    var grid: RainGrid? = null
        set(value) {
            if (field !== value) {
                field = value
                basePaths = null
                invalidate()
            }
        }
    var hrrrLoop: HrrrLoop? = null
        set(value) {
            if (field !== value) {
                field = value
                basePaths = null
                lastDrawnHrrrFrame = -1
                invalidate()
            }
        }
    var hrrrFrameIndex: Int = 0
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var layer: RainLayer = RainLayer.AMOUNT
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var hourPos: Double = 0.0
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var pinLabel: String = ""

    private val size = RainGridRaster.DEFAULT_SIZE_PX
    private val pixels = IntArray(size * size)
    private val raster = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private var hrrrBitmap: Bitmap? = null
    private var lastDrawnHrrrFrame: Int = -1
    private val mapRect = RectF()
    private var basePaths: List<Pair<BaseMap.Kind, Path>>? = null

    private val density = resources.displayMetrics.density
    private val rasterPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val landBg = Paint().apply { color = RainMapStyle.MAP_LAND_ARGB }
    private val coastPaint = line(RainMapStyle.COAST_ARGB, RainMapStyle.COAST_WIDTH_DP)
    private val countryPaint = line(RainMapStyle.COUNTRY_ARGB, RainMapStyle.COUNTRY_WIDTH_DP)
    private val statePaint = line(RainMapStyle.STATE_ARGB, RainMapStyle.STATE_WIDTH_DP)
    private val pinOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RainMapStyle.PIN_OUTER_ARGB }
    private val pinInner = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RainMapStyle.PIN_INNER_ARGB }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * density
        isFakeBoldText = true
        setShadowLayer(3f * density, 0f, 1f * density, Color.BLACK)
    }

    private fun line(color: Int, widthDp: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = widthDp * density
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val side = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) w else minOf(w, h)
        setMeasuredDimension(w, if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) h else side)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val side = minOf(w, h).toFloat()
        mapRect.set((w - side) / 2f, (h - side) / 2f, (w + side) / 2f, (h + side) / 2f)
        basePaths = null
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(mapRect, landBg)
        val hrrr = hrrrLoop
        val g = grid
        if (hrrr != null && hrrr.frames.isNotEmpty()) {
            drawHrrr(canvas, hrrr)
        } else if (g != null) {
            drawOpenMeteo(canvas, g)
        } else {
            return
        }

        val cx = mapRect.centerX()
        val cy = mapRect.centerY()
        canvas.drawCircle(cx, cy, RainMapStyle.PIN_OUTER_RADIUS_DP * density, pinOuter)
        canvas.drawCircle(cx, cy, RainMapStyle.PIN_INNER_RADIUS_DP * density, pinInner)
        if (pinLabel.isNotEmpty()) canvas.drawText(pinLabel, cx + 10f * density, cy + 5f * density, labelPaint)
    }

    private fun drawHrrr(canvas: Canvas, loop: HrrrLoop) {
        val idx = hrrrFrameIndex.coerceIn(0, loop.frames.lastIndex)
        val img = loop.frames[idx].image
        val bmp = hrrrBitmap?.takeIf { it.width == img.width && it.height == img.height }
            ?: Bitmap.createBitmap(img.width, img.height, Bitmap.Config.ARGB_8888).also {
                hrrrBitmap?.recycle()
                hrrrBitmap = it
                lastDrawnHrrrFrame = -1
            }
        if (lastDrawnHrrrFrame != idx) {
            bmp.setPixels(img.pixels, 0, img.width, 0, 0, img.width, img.height)
            lastDrawnHrrrFrame = idx
        }
        canvas.save()
        canvas.clipRect(mapRect)
        // Draw radar echoes underneath coastlines/borders so heavy storms never obscure geography.
        canvas.drawBitmap(bmp, null, mapRect, rasterPaint)
        val paths = basePaths ?: buildPathsForBox(loop.box).also { basePaths = it }
        drawBasePaths(canvas, paths)
        canvas.restore()
    }

    private fun drawOpenMeteo(canvas: Canvas, g: RainGrid) {
        canvas.save()
        canvas.clipRect(mapRect)
        val paths = basePaths ?: buildPathsForGrid(g).also { basePaths = it }
        drawBasePaths(canvas, paths)
        RainGridRaster.render(g, layer, hourPos, size, size, pixels)
        raster.setPixels(pixels, 0, size, 0, 0, size, size)
        canvas.drawBitmap(raster, null, mapRect, rasterPaint)
        canvas.restore()
    }

    private fun drawBasePaths(canvas: Canvas, paths: List<Pair<BaseMap.Kind, Path>>) {
        for ((kind, path) in paths) {
            canvas.drawPath(
                path,
                when (kind) {
                    BaseMap.Kind.COAST, BaseMap.Kind.LAKE -> coastPaint
                    BaseMap.Kind.COUNTRY -> countryPaint
                    BaseMap.Kind.STATE -> statePaint
                },
            )
        }
    }

    private fun buildPathsForGrid(g: RainGrid): List<Pair<BaseMap.Kind, Path>> =
        BaseMap.linesFor(g).map { line ->
            val path = Path()
            for (k in line.lats.indices) {
                val x = mapRect.left + BaseMap.x(g, line.lons[k], mapRect.width())
                val y = mapRect.top + BaseMap.y(g, line.lats[k], mapRect.height())
                if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            line.kind to path
        }

    private fun buildPathsForBox(b: RadarBox): List<Pair<BaseMap.Kind, Path>> =
        BaseMap.linesIn(b.minLat, b.maxLat, b.minLon, b.maxLon).map { line ->
            val path = Path()
            for (k in line.lats.indices) {
                val x = mapRect.left + b.x(line.lons[k], mapRect.width())
                val y = mapRect.top + b.y(line.lats[k], mapRect.height())
                if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            line.kind to path
        }
}

package com.weatherwidget.widget

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.R
import com.weatherwidget.shared.graph.ZoomStage
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.widget.handlers.HeaderConstants
import com.weatherwidget.widget.handlers.TemperatureHeaderFit
import com.weatherwidget.widget.handlers.TemperatureWidgetState
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Verifies [TemperatureHeaderFit.headerBandBottomPx] against the real inflated `widget_weather.xml`
 * layout so `HEADER_ROW_CENTER_DP` cannot drift silently from the RemoteViews header geometry.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class TemperatureHeaderBandLayoutRoboTest {

    @Test
    fun `headerBandBottomPx covers laid-out header icon, current temp, and settings gear at Fold-4 width`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val density = context.resources.displayMetrics.density
        val widgetWidthDp = 662
        val widgetHeightDp = 465

        val header = TemperatureWidgetState.HeaderState(
            sourceIndicator = "NWS",
            iconRes = R.drawable.ic_weather_clear,
            currentTemp = "62.8°",
            currentTempSizeDp = HeaderConstants.CURRENT_TEMP_TEXT_SIZE_DP,
            deltaText = "+3.4",
            deltaColor = 0xFFFF9F0A.toInt(),
            precipProbability = null,
            precipTextSizeDp = 16f,
            isPrecipVisible = false,
            isCurrentTempVisible = true,
            isDeltaVisible = true,
            isStaleEstimate = false,
            allApiSourceLabels = listOf("NWS", "OM"),
            dateText = "Wed 9",
        )
        val resolved = TemperatureHeaderFit.resolve(
            context = context,
            header = header,
            widthDp = widgetWidthDp,
            numRows = 5,
            zoom = ZoomWindow(
                stage = ZoomStage.NARROW,
                backHours = 2L,
                forwardHours = 2L,
                navJump = 1,
                labelInterval = 1,
                smoothIterations = 1,
            ),
            centerTime = LocalDateTime.of(2026, 12, 8, 14, 45),
            today = LocalDate.of(2026, 12, 8),
        )
        val bitmapScale = 0.326f
        val predictedBottomViewPx =
            TemperatureHeaderFit.headerBandBottomPx(context, resolved, header, bitmapScale) / bitmapScale

        val root = LayoutInflater.from(context).inflate(R.layout.widget_weather, null) as ViewGroup
        listOf(
            R.id.graph_view,
            R.id.current_weather_container,
            R.id.weather_icon_touch_zone,
            R.id.weather_icon,
            R.id.current_temp,
            R.id.header_date_center,
            R.id.top_right_header_container,
            R.id.settings_icon,
        ).forEach { root.findViewById<View>(it).visibility = View.VISIBLE }

        val scaledIconPx = (HeaderConstants.WEATHER_ICON_SIZE_DP * resolved.headerScale * density).toInt()
        val weatherIcon = root.findViewById<ImageView>(R.id.weather_icon)
        weatherIcon.layoutParams = weatherIcon.layoutParams.apply {
            width = scaledIconPx
            height = scaledIconPx
        }
        val currentTemp = root.findViewById<TextView>(R.id.current_temp)
        currentTemp.text = header.currentTemp
        currentTemp.setTextSize(
            android.util.TypedValue.COMPLEX_UNIT_DIP,
            header.currentTempSizeDp * resolved.headerScale,
        )
        val headerDate = root.findViewById<TextView>(R.id.header_date_center)
        headerDate.text = header.dateText
        headerDate.setTextSize(
            android.util.TypedValue.COMPLEX_UNIT_DIP,
            HeaderConstants.DATE_TEXT_SIZE_DP * resolved.headerScale,
        )

        val w = (widgetWidthDp * density).toInt()
        val h = (widgetHeightDp * density).toInt()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)

        fun bottomInRoot(v: View): Int {
            var y = v.bottom
            var p = v.parent as? View
            while (p != null && p !== root) {
                y += p.top
                p = p.parent as? View
            }
            return y
        }

        val iconBottom = bottomInRoot(weatherIcon)
        val tempBottom = bottomInRoot(currentTemp)
        val dateBottom = bottomInRoot(headerDate)
        val gearBottom = bottomInRoot(root.findViewById(R.id.settings_icon))
        println(
            "headerScale=${resolved.headerScale} predictedBottomViewPx=$predictedBottomViewPx " +
                "iconBottom=$iconBottom tempBottom=$tempBottom dateBottom=$dateBottom gearBottom=$gearBottom",
        )
        assertTrue(
            "headerBandBottomPx ($predictedBottomViewPx) must cover weather_icon bottom ($iconBottom)",
            predictedBottomViewPx >= iconBottom - 1f,
        )
        assertTrue(
            "headerBandBottomPx ($predictedBottomViewPx) must cover current_temp bottom ($tempBottom)",
            predictedBottomViewPx >= tempBottom - 1f,
        )
        assertTrue(
            "headerBandBottomPx ($predictedBottomViewPx) must cover header_date_center bottom ($dateBottom)",
            predictedBottomViewPx >= dateBottom - 1f,
        )
        assertTrue(
            "headerBandBottomPx ($predictedBottomViewPx) must cover settings_icon bottom ($gearBottom)",
            predictedBottomViewPx >= gearBottom - 1f,
        )
    }
}

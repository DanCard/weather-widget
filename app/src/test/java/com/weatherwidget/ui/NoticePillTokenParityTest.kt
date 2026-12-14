package com.weatherwidget.ui

import com.weatherwidget.shared.ui.NoticePillStyle
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Android XML can't read Kotlin constants directly, so this pins the home-screen widget
 * (`widget_message_banner`), full-screen viewer (`fullscreen_banner`), and pill drawable
 * (`widget_message_bg.xml`) to `:shared` [NoticePillStyle], keeping Android and desktop
 * notices visually identical (plans/261214-unified-notice-pill-cross-platform.md).
 */
@Category(ShortDuration::class)
class NoticePillTokenParityTest {
    private val resDir = sequenceOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
    private val androidNs = "http://schemas.android.com/apk/res/android"

    private fun parse(path: String): Element =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(resDir, path)).documentElement

    private fun Element.attr(name: String): String = getAttributeNS(androidNs, name)

    private fun Element.findById(id: String): Element {
        val nodes = getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            if (el.attr("id") == "@+id/$id") return el
        }
        error("No element with id=$id")
    }

    private fun formatArgb(argb: Long): String = "#%08X".format(argb and 0xFFFFFFFFL)

    @Test
    fun `widget_message_bg drawable matches shared NoticePillStyle`() {
        val shape = parse("drawable/widget_message_bg.xml")
        assertEquals("rectangle", shape.attr("shape"))

        val solid = shape.getElementsByTagName("solid").item(0) as Element
        assertEquals(formatArgb(NoticePillStyle.BACKGROUND_ARGB), solid.attr("color").uppercase())

        val corners = shape.getElementsByTagName("corners").item(0) as Element
        assertEquals("${NoticePillStyle.CORNER_RADIUS_DP}dp", corners.attr("radius"))

        assertEquals("Notice pill should be borderless to match desktop", 0, shape.getElementsByTagName("stroke").length)
    }

    @Test
    fun `widget_message_banner and fullscreen_banner match shared NoticePillStyle`() {
        val targets = listOf(
            "layout/widget_weather.xml" to "widget_message_banner",
            "layout/activity_fullscreen_widget.xml" to "fullscreen_banner",
        )
        for ((path, id) in targets) {
            val el = parse(path).findById(id)
            println("NoticePillTokenParity: $path#$id gravity=${el.attr("layout_gravity")} size=${el.attr("textSize")}")
            assertEquals("$path#$id gravity", "bottom|center_horizontal", el.attr("layout_gravity"))
            assertEquals("$path#$id background", "@drawable/widget_message_bg", el.attr("background"))
            assertEquals("$path#$id marginHorizontal", "${NoticePillStyle.MARGIN_HORIZONTAL_DP}dp", el.attr("layout_marginHorizontal"))
            assertEquals("$path#$id marginBottom", "${NoticePillStyle.MARGIN_BOTTOM_DP}dp", el.attr("layout_marginBottom"))
            assertEquals("$path#$id paddingHorizontal", "${NoticePillStyle.PADDING_HORIZONTAL_DP}dp", el.attr("paddingHorizontal"))
            assertEquals("$path#$id paddingVertical", "${NoticePillStyle.PADDING_VERTICAL_DP}dp", el.attr("paddingVertical"))
            assertEquals("$path#$id textColor", formatArgb(NoticePillStyle.TEXT_ARGB), el.attr("textColor").uppercase())
            assertEquals("$path#$id textSize", "${NoticePillStyle.TEXT_SIZE_SP}sp", el.attr("textSize"))
            assertEquals("$path#$id maxLines", NoticePillStyle.MAX_LINES.toString(), el.attr("maxLines"))
            assertEquals("$path#$id text gravity", "center", el.attr("gravity"))
            assertTrue("$path#$id should use regular text weight", el.attr("textStyle").isEmpty())
        }
    }
}

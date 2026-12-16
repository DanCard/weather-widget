package com.weatherwidget.desktop

import com.weatherwidget.test.category.ShortDuration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class PanelOutputFormatterTest {

    private fun sampleInput(
        state: PanelDisplayState = PanelDisplayState.LIVE,
        tempValue: Double? = 72.5,
        unit: String = "F",
        tempText: String = "72.5°",
        deltaValue: Double? = 1.2,
        deltaText: String? = "+1.2",
        tooltip: String = "Weather Widget — measured just now",
    ) = PanelStatusInput(
        tempValue = tempValue,
        unit = unit,
        tempText = tempText,
        deltaValue = deltaValue,
        deltaText = deltaText,
        state = state,
        detail = "measured",
        age = "just now",
        tooltip = tooltip,
        clickCmd = "touch /tmp/.show",
    )

    @Test
    fun `waybar renders valid single-line JSON with theme-neutral text and state class`() {
        val raw = PanelOutputFormatter.renderWaybar(sampleInput())
        assertTrue("must end with newline", raw.endsWith("\n"))
        assertEquals("must be single-line JSON", 1, raw.trimEnd('\n').lines().size)

        val obj = Json.parseToJsonElement(raw).jsonObject
        assertEquals("72.5° +1.2", obj["text"]?.jsonPrimitive?.content)
        assertEquals("Weather Widget — measured just now", obj["tooltip"]?.jsonPrimitive?.content)
        assertEquals("live", obj["class"]?.jsonPrimitive?.content)
        // Must not hardcode yellow foreground hex so light/dark Waybar themes stay legible.
        assertFalse(raw.contains(PanelIpcServer.LIVE_COLOR))
    }

    @Test
    fun `waybar maps stale, launcher missing, and unavailable to expected CSS classes`() {
        val stale = Json.parseToJsonElement(
            PanelOutputFormatter.renderWaybar(sampleInput(state = PanelDisplayState.STALE)),
        ).jsonObject
        assertEquals("stale", stale["class"]?.jsonPrimitive?.content)

        val warning = Json.parseToJsonElement(
            PanelOutputFormatter.renderWaybar(
                sampleInput(state = PanelDisplayState.LAUNCHER_MISSING, tempText = "72.5° ⚠", deltaText = null),
            ),
        ).jsonObject
        assertEquals("warning", warning["class"]?.jsonPrimitive?.content)
        assertEquals("72.5° ⚠", warning["text"]?.jsonPrimitive?.content)

        val offline = Json.parseToJsonElement(
            PanelOutputFormatter.renderWaybar(
                sampleInput(state = PanelDisplayState.UNAVAILABLE, tempValue = null, tempText = "--", deltaValue = null, deltaText = null),
            ),
        ).jsonObject
        assertEquals("disconnected", offline["class"]?.jsonPrimitive?.content)
        assertEquals("--", offline["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun `polybar applies color tags for delta, stale, and warning states`() {
        assertEquals(
            "72.5° %{F${PanelIpcServer.DELTA_COLOR}}+1.2%{F-}\n",
            PanelOutputFormatter.renderPolybar(sampleInput()),
        )
        assertEquals(
            "72.5°\n",
            PanelOutputFormatter.renderPolybar(sampleInput(deltaValue = null, deltaText = null)),
        )
        assertEquals(
            "%{F${PanelIpcServer.STALE_COLOR}}72.5°%{F-} %{F${PanelIpcServer.DELTA_COLOR}}+1.2%{F-}\n",
            PanelOutputFormatter.renderPolybar(sampleInput(state = PanelDisplayState.STALE)),
        )
        assertEquals(
            "%{F${PanelIpcServer.WARN_COLOR}}72.5° ⚠%{F-}\n",
            PanelOutputFormatter.renderPolybar(
                sampleInput(state = PanelDisplayState.LAUNCHER_MISSING, tempText = "72.5° ⚠", deltaText = null),
            ),
        )
    }

    @Test
    fun `plain omits color markup and joins temp and delta cleanly`() {
        assertEquals("72.5° +1.2\n", PanelOutputFormatter.renderPlain(sampleInput()))
        assertEquals("22.5°\n", PanelOutputFormatter.renderPlain(sampleInput(tempText = "22.5°", deltaText = null)))
    }

    @Test
    fun `structured json includes typed numeric fields and escapes special characters`() {
        val raw = PanelOutputFormatter.renderJson(
            sampleInput(
                tempValue = 21.4,
                unit = "C",
                tempText = "21.4°",
                deltaValue = -0.8,
                deltaText = "-0.8",
                tooltip = "Line \"1\"\nPath\\to\\app",
            ),
        )
        val obj = Json.parseToJsonElement(raw).jsonObject
        assertEquals("live", obj["status"]?.jsonPrimitive?.content)
        assertEquals(21.4, obj["temp"]?.jsonPrimitive?.doubleOrNull)
        assertEquals("C", obj["unit"]?.jsonPrimitive?.content)
        assertEquals("21.4°", obj["tempText"]?.jsonPrimitive?.content)
        assertEquals(-0.8, obj["delta"]?.jsonPrimitive?.doubleOrNull)
        assertEquals("-0.8", obj["deltaText"]?.jsonPrimitive?.content)
        assertEquals("21.4° -0.8", obj["text"]?.jsonPrimitive?.content)
        assertEquals("Line \"1\"\nPath\\to\\app", obj["tooltip"]?.jsonPrimitive?.content)
        assertEquals("measured", obj["detail"]?.jsonPrimitive?.content)
        assertEquals("just now", obj["age"]?.jsonPrimitive?.content)
    }

    @Test
    fun `structured json emits null for absent temp and delta`() {
        val raw = PanelOutputFormatter.renderJson(
            sampleInput(
                state = PanelDisplayState.UNAVAILABLE,
                tempValue = null,
                tempText = "--",
                deltaValue = null,
                deltaText = null,
            ),
        )
        val obj = Json.parseToJsonElement(raw).jsonObject
        assertEquals("disconnected", obj["status"]?.jsonPrimitive?.content)
        assertNull(obj["temp"]?.jsonPrimitive?.doubleOrNull)
        assertEquals("null", obj["temp"].toString())
        assertEquals("null", obj["delta"].toString())
        assertEquals("null", obj["deltaText"].toString())
    }

    @Test
    fun `PanelFormat parse is case-insensitive and trims whitespace`() {
        assertEquals(PanelFormat.WAYBAR, PanelFormat.parse("  WAYBAR\n"))
        assertEquals(PanelFormat.POLYBAR, PanelFormat.parse("polybar"))
        assertEquals(PanelFormat.PLAIN, PanelFormat.parse("Plain\r\n"))
        assertEquals(PanelFormat.JSON, PanelFormat.parse("json"))
        assertEquals(PanelFormat.GENMON, PanelFormat.parse("genmon"))
        assertNull(PanelFormat.parse("unknown"))
        assertNull(PanelFormat.parse(null))
    }
}

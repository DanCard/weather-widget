package com.weatherwidget.desktop

import java.util.Locale

/** Output formats served by the desktop daemon's panel IPC socket (`weather-panel.sock`). */
enum class PanelFormat(val wireName: String) {
    GENMON("genmon"),
    WAYBAR("waybar"),
    POLYBAR("polybar"),
    PLAIN("plain"),
    JSON("json"),
    ;

    companion object {
        fun parse(raw: String?): PanelFormat? {
            val normalized = raw?.trim()?.lowercase(Locale.US) ?: return null
            return entries.firstOrNull { it.wireName == normalized }
        }
    }
}

/** Semantic state of the panel readout, mapped to Waybar CSS classes and Polybar/Genmon colors. */
enum class PanelDisplayState(val wireClass: String) {
    LIVE("live"),
    STALE("stale"),
    LAUNCHER_MISSING("warning"),
    UNAVAILABLE("disconnected"),
}

/** Resolved values needed to render every panel bar format consistently from one snapshot. */
data class PanelStatusInput(
    val tempValue: Double?,
    val unit: String,
    val tempText: String,
    val deltaValue: Double?,
    val deltaText: String?,
    val state: PanelDisplayState,
    val detail: String,
    val age: String,
    val tooltip: String,
    val clickCmd: String,
    val tempFontSize: Int = PanelIpcServer.DEFAULT_TEMP_FONT_SIZE,
    val deltaFontSize: Int = PanelIpcServer.DEFAULT_DELTA_FONT_SIZE,
) {
    val combinedText: String
        get() = if (deltaText != null) "$tempText $deltaText" else tempText
}

/** Pre-rendered panel outputs for one snapshot so socket accepts stay sub-millisecond. */
data class PanelRenderBundle(
    val genmon: String,
    val waybar: String,
    val polybar: String,
    val plain: String,
    val json: String,
) {
    fun forFormat(format: PanelFormat): String = when (format) {
        PanelFormat.GENMON -> genmon
        PanelFormat.WAYBAR -> waybar
        PanelFormat.POLYBAR -> polybar
        PanelFormat.PLAIN -> plain
        PanelFormat.JSON -> json
    }

    companion object {
        fun fromGenmonOnly(genmonMarkup: String): PanelRenderBundle = PanelRenderBundle(
            genmon = genmonMarkup,
            waybar = """{"text":"--","tooltip":"Weather Widget","class":"disconnected"}""" + "\n",
            polybar = "%{F${PanelIpcServer.STALE_COLOR}}--%{F-}\n",
            plain = "--\n",
            json = """{"status":"disconnected","temp":null,"unit":"F","tempText":"--","delta":null,"deltaText":null,"text":"--","tooltip":"Weather Widget","detail":"no data","age":"unknown"}""" + "\n",
        )
    }
}

/**
 * Pure renderer converting a [PanelStatusInput] into XFCE Genmon, Waybar JSON, Polybar markup,
 * plain text (KDE Command Output / i3blocks / scripts), and structured JSON.
 */
object PanelOutputFormatter {

    fun renderAll(input: PanelStatusInput): PanelRenderBundle = PanelRenderBundle(
        genmon = renderGenmon(input),
        waybar = renderWaybar(input),
        polybar = renderPolybar(input),
        plain = renderPlain(input),
        json = renderJson(input),
    )

    fun renderGenmon(input: PanelStatusInput): String {
        val color = when (input.state) {
            PanelDisplayState.LIVE -> PanelIpcServer.LIVE_COLOR
            PanelDisplayState.STALE, PanelDisplayState.UNAVAILABLE -> PanelIpcServer.STALE_COLOR
            PanelDisplayState.LAUNCHER_MISSING -> PanelIpcServer.WARN_COLOR
        }
        return PanelIpcServer.buildPanelMarkup(
            body = input.tempText,
            color = color,
            deltaText = input.deltaText,
            tooltip = input.tooltip,
            clickCmd = input.clickCmd,
            tempFontSize = input.tempFontSize,
            deltaFontSize = input.deltaFontSize,
        )
    }

    /**
     * Waybar custom module JSON (`"return-type": "json"`). Deliberately avoids forcing a light/dark
     * text color on the temperature so it inherits the user's Waybar theme foreground while exposing
     * CSS classes (`live`, `stale`, `warning`, `disconnected`).
     */
    fun renderWaybar(input: PanelStatusInput): String =
        buildString {
            append('{')
            append("\"text\":\"")
            append(jsonEscape(input.combinedText))
            append("\",\"tooltip\":\"")
            append(jsonEscape(input.tooltip))
            append("\",\"class\":\"")
            append(jsonEscape(input.state.wireClass))
            append("\"}\n")
        }

    fun renderPolybar(input: PanelStatusInput): String = when (input.state) {
        PanelDisplayState.LIVE -> {
            if (input.deltaText != null) {
                "${input.tempText} %{F${PanelIpcServer.DELTA_COLOR}}${input.deltaText}%{F-}\n"
            } else {
                "${input.tempText}\n"
            }
        }
        PanelDisplayState.STALE -> {
            if (input.deltaText != null) {
                "%{F${PanelIpcServer.STALE_COLOR}}${input.tempText}%{F-} %{F${PanelIpcServer.DELTA_COLOR}}${input.deltaText}%{F-}\n"
            } else {
                "%{F${PanelIpcServer.STALE_COLOR}}${input.tempText}%{F-}\n"
            }
        }
        PanelDisplayState.UNAVAILABLE -> "%{F${PanelIpcServer.STALE_COLOR}}${input.tempText}%{F-}\n"
        PanelDisplayState.LAUNCHER_MISSING -> "%{F${PanelIpcServer.WARN_COLOR}}${input.tempText}%{F-}\n"
    }

    fun renderPlain(input: PanelStatusInput): String = "${input.combinedText}\n"

    fun renderJson(input: PanelStatusInput): String = buildString {
        append('{')
        append("\"status\":\"").append(jsonEscape(input.state.wireClass)).append("\",")
        append("\"temp\":").append(formatJsonNumber(input.tempValue)).append(',')
        append("\"unit\":\"").append(jsonEscape(input.unit)).append("\",")
        append("\"tempText\":\"").append(jsonEscape(input.tempText)).append("\",")
        append("\"delta\":").append(formatJsonNumber(input.deltaValue)).append(',')
        append("\"deltaText\":")
        if (input.deltaText != null) {
            append('"').append(jsonEscape(input.deltaText)).append('"')
        } else {
            append("null")
        }
        append(',')
        append("\"text\":\"").append(jsonEscape(input.combinedText)).append("\",")
        append("\"tooltip\":\"").append(jsonEscape(input.tooltip)).append("\",")
        append("\"detail\":\"").append(jsonEscape(input.detail)).append("\",")
        append("\"age\":\"").append(jsonEscape(input.age)).append("\"}\n")
    }

    private fun formatJsonNumber(value: Double?): String {
        if (value == null || !value.isFinite()) return "null"
        return String.format(Locale.US, "%.1f", value)
    }

    internal fun jsonEscape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    append(ch)
                }
            }
        }
    }
}

package com.weatherwidget.desktop

import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/**
 * `DesktopConfig` is one object with two independent writers: the Settings window and the popup
 * (window geometry, zoom, pan, view mode, day clicks). Both persist the whole object, so whoever
 * saved last used to clobber the other — which is how a changed Hourly Zoom span reverted on save.
 *
 * `withSettingsFrom` is the ownership split that makes the Settings window able to rebase an
 * in-progress draft onto a newer baseline instead of being reset by it. These tests pin that split
 * from both directions: settings edits survive a popup save, and popup state survives a settings save.
 */
@Category(ShortDuration::class)
class SettingsDraftRebaseTest {

    private fun config(
        headerRainLookaheadHours: Int = 2,
        zoomFactor: Float = DesktopGraphUtils.DEFAULT_ZOOM_FACTOR,
        windowX: Float? = null,
        viewMode: ViewMode = ViewMode.DAILY,
        personalStationDiscount: Int = 95,
    ) = DesktopConfig(
        lat = 37.42,
        lon = -122.08,
        label = "Test",
        zoomFactor = zoomFactor,
        windowX = windowX,
        viewMode = viewMode,
        settings = DesktopSettings(
            headerRainLookaheadHours = headerRainLookaheadHours,
            personalStationDiscount = personalStationDiscount,
        ),
    )

    @Test
    fun `an unsaved settings edit survives a popup config save`() {
        val baseline = config(headerRainLookaheadHours = 2)

        // 1. User drags a Settings slider to 6. Draft only — not yet persisted.
        val draft = baseline.copy(settings = baseline.settings.copy(headerRainLookaheadHours = 6))

        // 2. Within the 5s auto-save window the popup persists something of its own: the window was
        //    nudged, so Main writes windowX off the PERSISTED config, which still says 2h.
        val newBaseline = baseline.copy(windowX = 120f)

        // 3. The Settings window rebases instead of resetting.
        val rebased = newBaseline.withSettingsFrom(draft)

        assertEquals("the user's 6h edit must survive", 6, rebased.settings.headerRainLookaheadHours)
        assertEquals("the popup's window move must survive too", 120f, rebased.windowX)
    }

    @Test
    fun `saving settings does not clobber popup state that moved underneath it`() {
        // The mirror image: the draft carries a stale copy of every popup field, so saving the draft
        // verbatim would rewind the window position and zoom the user just changed.
        val baseline = config(headerRainLookaheadHours = 2, zoomFactor = 0.3f, windowX = 10f)
        val draft = baseline.copy(settings = baseline.settings.copy(headerRainLookaheadHours = 8))

        val newBaseline = baseline.copy(zoomFactor = 0.75f, windowX = 900f, viewMode = ViewMode.TEMPERATURE)
        val saved = newBaseline.withSettingsFrom(draft)

        assertEquals(8, saved.settings.headerRainLookaheadHours)
        assertEquals("zoom must stay where the popup put it", 0.75f, saved.zoomFactor)
        assertEquals("window position must stay where the popup put it", 900f, saved.windowX)
        assertEquals("view mode must stay where the popup put it", ViewMode.TEMPERATURE, saved.viewMode)
    }

    @Test
    fun `dirty is computed on settings fields only`() {
        // Comparing whole configs latched dirty forever the moment the popup moved its window — and a
        // save in that state wrote the stale geometry back.
        val baseline = config(windowX = 10f)
        val untouchedDraft = baseline

        val movedWindow = baseline.copy(windowX = 999f)
        assertNotEquals("whole-config comparison would call this dirty", movedWindow, untouchedDraft)
        assertEquals(
            "settings-only comparison must call it clean",
            movedWindow,
            movedWindow.withSettingsFrom(untouchedDraft),
        )

        val editedDraft = baseline.copy(settings = baseline.settings.copy(personalStationDiscount = 40))
        assertNotEquals(
            "a real settings edit must still read dirty",
            movedWindow,
            movedWindow.withSettingsFrom(editedDraft),
        )
    }

    @Test
    fun `every settings-owned field carries across a rebase`() {
        // Guards the merge list: a field added to the Settings UI but forgotten in withSettingsFrom
        // would silently revert exactly the way narrowZoomSpanHours did.
        val baseline = config()
        val draft = baseline.copy(settings = baseline.settings.copy(
            weatherSource = "OPEN_METEO",
            visibleSources = listOf("OPEN_METEO"),
            apiKeys = mapOf("SILURIAN" to "abc"),
            headerRainLookaheadHours = 8,
            personalStationDiscount = 10,
            useCelsius = !baseline.settings.useCelsius,
            todayOverlayDelta = true,
            todayOverlayDominantTemp = true,
        ))
        val rebased = baseline.copy(windowX = 5f).withSettingsFrom(draft)

        assertEquals(
            "rebased draft must be settings-identical to the draft",
            draft.settings,
            rebased.settings,
        )
    }

    @Test
    fun `settings diff names the field and both values`() {
        val before = config(headerRainLookaheadHours = 2)
        val after = before.copy(settings = before.settings.copy(headerRainLookaheadHours = 6))
        assertEquals(listOf("headerRainLookaheadHours: 2 -> 6"), after.settingsDiffFrom(before))
        assertTrue("identical configs must diff empty", before.settingsDiffFrom(before).isEmpty())
    }

    @Test
    fun `popup-only changes do not appear in the settings diff`() {
        val before = config(windowX = 1f, zoomFactor = 0.2f)
        val after = before.copy(windowX = 2f, zoomFactor = 0.9f, hourlyOffset = 4, dateOffset = 2)
        assertTrue(
            "window/zoom/pan churn must not read as a settings change: ${after.settingsDiffFrom(before)}",
            after.settingsDiffFrom(before).isEmpty(),
        )
    }

    @Test
    fun `a stale popup save cannot clobber a fresh settings edit`() {
        val persisted = config(headerRainLookaheadHours = 1)
        val stalePopupDraft = config(headerRainLookaheadHours = 6, zoomFactor = 0.5f)

        val merged = mergeNonSettingsSave(persisted, stalePopupDraft, allowWeatherSourceChange = true)

        assertEquals("the fresh settings edit must survive", 1, merged.settings.headerRainLookaheadHours)
        assertEquals("the popup's zoom must pass through", 0.5f, merged.zoomFactor)
    }

    @Test
    fun `weatherSource passes through only when the writer may change it`() {
        val persisted = config().copy(settings = config().settings.copy(weatherSource = "NWS"))
        val draft = config().copy(settings = config().settings.copy(weatherSource = "OPEN_METEO"))

        assertEquals(
            "the popup/location-picker may change the active source",
            "OPEN_METEO",
            mergeNonSettingsSave(persisted, draft, allowWeatherSourceChange = true).settings.weatherSource,
        )
        assertEquals(
            "other writers must not clobber the active source",
            "NWS",
            mergeNonSettingsSave(persisted, draft, allowWeatherSourceChange = false).settings.weatherSource,
        )
    }

    @Test
    fun `actualsProviders passes through only when the writer may change it`() {
        val persisted = config().copy(settings = config().settings.copy(actualsProviders = emptyMap()))
        val draft = config().copy(settings = config().settings.copy(actualsProviders = mapOf("SILURIAN" to "SYNOPTIC")))

        assertEquals(
            "the Current Observations window may change actuals providers",
            mapOf("SILURIAN" to "SYNOPTIC"),
            mergeNonSettingsSave(persisted, draft, allowWeatherSourceChange = false, allowActualsProvidersChange = true).settings.actualsProviders,
        )
        assertEquals(
            "other writers must not change actuals providers",
            emptyMap<String, String>(),
            mergeNonSettingsSave(persisted, draft, allowWeatherSourceChange = false, allowActualsProvidersChange = false).settings.actualsProviders,
        )
    }

    @Test
    fun `every settings-owned field is preserved by the merge`() {
        // Guards the merge list: a settings field the merge forgets would revert the same way
        // narrowZoomSpanHours did.
        val persisted = config().copy(settings = config().settings.copy(
            weatherSource = "OPEN_METEO",
            visibleSources = listOf("OPEN_METEO", "NWS"),
            apiKeys = mapOf("SILURIAN" to "abc"),
            headerRainLookaheadHours = 4,
            personalStationDiscount = 10,
            useCelsius = true,
            todayOverlayDelta = true,
            todayOverlayDominantTemp = true,
        ))
        // A stale draft whose settings fields are all different, carrying a popup zoom/pan change.
        val draft = config().copy(zoomFactor = 0.7f, hourlyOffset = 3)

        val merged = mergeNonSettingsSave(persisted, draft, allowWeatherSourceChange = false)

        assertEquals(
            "settings must come from the persisted config, not the stale draft",
            persisted.settings,
            merged.settings,
        )
        assertEquals("popup zoom must pass through", 0.7f, merged.zoomFactor)
        assertEquals("popup pan must pass through", 3, merged.hourlyOffset)
    }

    @Test
    fun `an external source-list change lands in an untouched draft`() {
        // Settings is open and the source list changes underneath it (a second Settings window,
        // the daemon). The draft never touched the list, so the change must be adopted — a two-way
        // rebase kept the draft's stale list and the auto-save wrote it straight back.
        val previous = config().copy(
            settings = config().settings.copy(visibleSources = listOf("NWS", "OPEN_METEO")),
        )
        val untouchedDraft = previous.copy(settings = previous.settings.copy(headerRainLookaheadHours = 7))
        val pickerSave = previous.copy(
            lat = 49.842, lon = 24.032, label = "Lviv",
            settings = previous.settings.copy(visibleSources = listOf("OPEN_METEO")),
        )

        val rebased = pickerSave.rebaseSettingsDraft(previous = previous, draft = untouchedDraft)

        assertEquals(listOf("OPEN_METEO"), rebased.settings.visibleSources)
        assertEquals("the pending 7h edit must survive alongside it", 7, rebased.settings.headerRainLookaheadHours)
        assertEquals(
            "with no edit in flight the rebased draft must read clean against the new baseline",
            pickerSave,
            pickerSave.withSettingsFrom(pickerSave.rebaseSettingsDraft(previous = previous, draft = previous)),
        )
    }

    @Test
    fun `an in-flight source-list edit beats a concurrent baseline change to the same field`() {
        // The draft's value differs from the previous baseline: that is a real unsaved edit and
        // it keeps priority, exactly as it did under the two-way rebase.
        val previous = config().copy(settings = config().settings.copy(visibleSources = listOf("NWS", "OPEN_METEO", "SILURIAN")))
        val editedDraft = previous.copy(settings = previous.settings.copy(visibleSources = listOf("NWS", "OPEN_METEO")))
        val newBaseline = previous.copy(settings = previous.settings.copy(visibleSources = listOf("OPEN_METEO", "SILURIAN")))

        val rebased = newBaseline.rebaseSettingsDraft(previous = previous, draft = editedDraft)

        assertEquals(listOf("NWS", "OPEN_METEO"), rebased.settings.visibleSources)
    }

    @Test
    fun `a popup source toggle lands in an untouched draft too`() {
        // Same mechanism, other writer: the popup header cycles weatherSource. Previously the open
        // Settings window's auto-save rewound it five seconds later.
        val previous = config().copy(settings = config().settings.copy(weatherSource = "NWS"))
        val popupSave = previous.copy(zoomFactor = 0.4f, settings = previous.settings.copy(weatherSource = "SILURIAN"))

        assertEquals("SILURIAN", popupSave.rebaseSettingsDraft(previous = previous, draft = previous).settings.weatherSource)
    }
}

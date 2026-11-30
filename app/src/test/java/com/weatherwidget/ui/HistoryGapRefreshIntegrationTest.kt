package com.weatherwidget.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.test.category.LongDuration
import com.weatherwidget.testutil.TestDatabase
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.widget.WidgetWorkScheduler
import com.weatherwidget.widget.testScopedWorkName
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [HistoryGapRefresh] through the real WidgetStateManager prefs, WidgetWorkScheduler and a test
 * WorkManager. Tablet 2026-11-27: the comparison screen's gap fetch was untargeted (forced_target:all)
 * and fired twice 22 s apart, spending 16 Google forecast/hours pages to fill a Tomorrow.io gap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(LongDuration::class)
class HistoryGapRefreshIntegrationTest {
    private lateinit var context: Context
    private lateinit var stateManager: WidgetStateManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WeatherDatabase.setDatabaseForTesting(TestDatabase.create())
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                // Never execute: the test reads what was enqueued, not worker output.
                .setExecutor { _ -> }
                .setTaskExecutor(SynchronousExecutor())
                .build(),
        )
        stateManager = WidgetStateManager(context)
    }

    @After
    fun tearDown() {
        WeatherDatabase.setIsTesting(false)
    }

    /** A forced sync of one source queues under that source's own name (plans/261130-…-samsung-job-stop.md). */
    private fun forcedWork(source: WeatherSource): List<WorkInfo> =
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(testScopedWorkName(WidgetWorkScheduler.forcedWorkName(source.id))).get()

    private fun oneTimeWork(): List<WorkInfo> =
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(testScopedWorkName(WidgetWorkScheduler.WORK_NAME_ONE_TIME)).get()

    @Test
    fun `gap fetch targets the missing source only`() {
        val enqueued = HistoryGapRefresh.request(context, stateManager, widgetId = 11, source = WeatherSource.TOMORROW_IO)

        val work = forcedWork(WeatherSource.TOMORROW_IO)
        println("enqueued=$enqueued tags=${work.map { it.tags }}")
        assertTrue(enqueued)
        assertEquals(1, work.size)
        assertTrue("nothing untargeted is queued", oneTimeWork().isEmpty())
        assertTrue(WidgetWorkScheduler.forcedTargetTag(WeatherSource.TOMORROW_IO.id) in work.single().tags)
        assertFalse(WidgetWorkScheduler.forcedTargetTag(null) in work.single().tags)
    }

    @Test
    fun `a second summary load within the cooldown asks nothing`() {
        assertTrue(HistoryGapRefresh.request(context, stateManager, widgetId = 11, source = WeatherSource.TOMORROW_IO))
        val second = HistoryGapRefresh.request(context, stateManager, widgetId = 11, source = WeatherSource.TOMORROW_IO)
        val otherSource = HistoryGapRefresh.request(context, stateManager, widgetId = 11, source = WeatherSource.NWS)

        val work = forcedWork(WeatherSource.TOMORROW_IO) + forcedWork(WeatherSource.NWS)
        println("second=$second otherSource=$otherSource work=${work.map { "${it.state} ${it.tags}" }}")
        assertFalse(second)
        // The cooldown is per source: another source's gap is still asked for, under its own name,
        // neither absorbed by nor waiting behind the pending Tomorrow.io sync.
        assertTrue(otherSource)
        assertEquals(
            setOf(WeatherSource.TOMORROW_IO.id, WeatherSource.NWS.id).map { WidgetWorkScheduler.forcedTargetTag(it) }.toSet(),
            work.flatMap { it.tags }.filter { it.startsWith("forced_target:") }.toSet(),
        )
        assertTrue("neither is BLOCKED", work.none { it.state == WorkInfo.State.BLOCKED })
    }
}

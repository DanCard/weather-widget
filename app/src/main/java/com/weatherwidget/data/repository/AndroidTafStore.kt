package com.weatherwidget.data.repository

import android.content.Context
import com.weatherwidget.shared.fog.TafSnapshot
import com.weatherwidget.shared.fog.TafStore

/**
 * Android's [TafStore]: the latest Aviation TAF snapshot in SharedPreferences, mirroring
 * [AndroidRadarNowStore] so background workers write and widget renderers read cleanly across
 * process lifetimes (`plans/261217-aviation-taf-fog-lift.md`).
 */
class AndroidTafStore(context: Context) : TafStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun read(): TafSnapshot? = TafSnapshot.decode(prefs.getString(KEY, null))

    override fun write(snapshot: TafSnapshot) {
        prefs.edit().putString(KEY, snapshot.encode()).apply()
    }

    private companion object {
        const val PREFS = "aviation_taf"
        const val KEY = "last_snapshot"
    }
}

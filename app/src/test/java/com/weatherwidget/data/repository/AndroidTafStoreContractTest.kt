package com.weatherwidget.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.weatherwidget.shared.contract.TafStoreContract
import com.weatherwidget.shared.fog.TafStore
import com.weatherwidget.test.category.MediumDuration
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Android SharedPreferences half of [TafStoreContract]; desktop half is `DesktopTafStoreContractTest`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@Category(MediumDuration::class)
class AndroidTafStoreContractTest : TafStoreContract() {
    override fun open(): () -> TafStore {
        val context: Context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("aviation_taf", Context.MODE_PRIVATE).edit().clear().commit()
        return { AndroidTafStore(context) }
    }
}

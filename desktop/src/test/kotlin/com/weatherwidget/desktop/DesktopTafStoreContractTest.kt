package com.weatherwidget.desktop

import com.weatherwidget.shared.contract.TafStoreContract
import com.weatherwidget.shared.fog.TafStore
import com.weatherwidget.test.category.ShortDuration
import org.junit.experimental.categories.Category
import java.io.File
import java.nio.file.Files

/** Desktop atomic-file half of [TafStoreContract]; Android half is `AndroidTafStoreContractTest`. */
@Category(ShortDuration::class)
class DesktopTafStoreContractTest : TafStoreContract() {
    override fun open(): () -> TafStore {
        val file = File(Files.createTempDirectory("taf_store_contract").toFile(), "taf-cache.json")
        return { FileTafStore(file) }
    }
}

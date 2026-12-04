package com.weatherwidget.desktop

import com.weatherwidget.shared.rainmap.RainLoopLoadError
import com.weatherwidget.test.category.ShortDuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.experimental.categories.Category

@Category(ShortDuration::class)
class RainLoopErrorRoutingTest {
    @Test
    fun `error text names the host and what failed`() {
        val host = "api.open-meteo.com"
        assertEquals(
            "$host no longer serves the rain loop (HTTP 404). It may have been taken down.",
            RainLoopLoadError.gone(host, 404).englishText(),
        )
        assertEquals("$host answered HTTP 503.", RainLoopLoadError(RainLoopLoadError.Kind.HTTP, host, 503).englishText())
        assertEquals(
            "Couldn't reach $host — check the network connection.",
            RainLoopLoadError(RainLoopLoadError.Kind.OFFLINE, host).englishText(),
        )
        assertEquals(
            "None of the rain loop's 100 images downloaded from $host.",
            RainLoopLoadError.noFrames(host, 100).englishText(),
        )
        assertEquals(
            "$host no longer serves the rain loop (HTTP 404). It may have been taken down.",
            RainLoopLoadError(RainLoopLoadError.Kind.GONE, host).englishText(),
        )
    }
}

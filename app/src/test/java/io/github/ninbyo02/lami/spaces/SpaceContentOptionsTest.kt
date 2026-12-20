package io.github.ninbyo02.lami.spaces

import org.junit.Assert.assertEquals
import org.junit.Test

class SpaceContentOptionsTest {
    @Test
    fun displaysOnlyIntegrationsExplicitlyRequestedByTheGeneratedPage() {
        assertEquals(
            SpaceContentOptions(),
            SpaceContentOptions.fromPage("<html><body>data-lami-calendar</body></html>"),
        )
        val page = """
            <html><head><meta name="lami-connections" content="gmail, DRIVE invalid"></head>
            <body><section data-lami-calendar></section></body></html>
        """.trimIndent()
        assertEquals(
            SpaceContentOptions(calendar = true, nativePanels = setOf(SpaceNativePanel.GMAIL, SpaceNativePanel.DRIVE)),
            SpaceContentOptions.fromPage(page),
        )
        assertEquals(
            SpaceContentOptions(weather = true),
            SpaceContentOptions.fromPage("<section data-lami-weather></section>"),
        )
    }
}

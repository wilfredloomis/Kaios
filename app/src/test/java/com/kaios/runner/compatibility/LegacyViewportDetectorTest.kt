package com.kaios.runner.compatibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class LegacyViewportDetectorTest {
    @Test fun detectsLandscapeCanvas() {
        withTempRoot { root ->
            File(root, "index.html").writeText(
                "<html><body><canvas id=\"game\" width=\"320\" height=\"240\"></canvas></body></html>",
            )
            val result = LegacyViewportDetector.detect(root, null)
            assertEquals(320, result.width)
            assertEquals(240, result.height)
            assertTrue(result.isLandscape)
        }
    }

    @Test fun detectsPortraitCanvas() {
        withTempRoot { root ->
            File(root, "index.html").writeText(
                "<html><body><canvas width=\"240\" height=\"320\"></canvas></body></html>",
            )
            val result = LegacyViewportDetector.detect(root, null)
            assertEquals(240, result.width)
            assertEquals(320, result.height)
        }
    }

    @Test fun manifestOrientationWins() {
        withTempRoot { root ->
            File(root, "index.html").writeText("<canvas width=\"240\" height=\"320\"></canvas>")
            val result = LegacyViewportDetector.detect(root, "landscape-primary")
            assertEquals(320, result.width)
            assertEquals(240, result.height)
            assertEquals("manifest-orientation", result.source)
        }
    }

    @Test fun defaultsToPortraitWithoutEvidence() {
        withTempRoot { root ->
            File(root, "index.html").writeText("<html><body><p>hello</p></body></html>")
            val result = LegacyViewportDetector.detect(root, null)
            assertEquals(240, result.width)
            assertEquals(320, result.height)
            assertEquals("default", result.source)
        }
    }

    @Test fun readsExplicitManifestOverride() {
        val spec = LegacyViewportDetector.fromManifestOverride(
            """{"name":"App","kai_runtime":{"viewport_profile":"legacy","viewport_width":352,"viewport_height":288}}"""
        )
        assertEquals(352, spec?.width)
        assertEquals(288, spec?.height)
        assertEquals("manifest-override", spec?.source)
    }

    @Test fun adaptiveProfileHasNoFixedViewport() {
        assertNull(
            LegacyViewportDetector.fromManifestOverride(
                """{"name":"PWA","kai_runtime":{"viewport_profile":"adaptive"}}"""
            )
        )
    }

    @Test fun ignoresOutOfRangeOverride() {
        assertNull(
            LegacyViewportDetector.fromManifestOverride(
                """{"kai_runtime":{"viewport_width":10,"viewport_height":10}}"""
            )
        )
    }

    @Test fun ignoresManifestWithoutOverride() {
        assertNull(LegacyViewportDetector.fromManifestOverride("""{"name":"Plain"}"""))
        assertNull(LegacyViewportDetector.fromManifestOverride("not json"))
    }

    /**
     * `adaptive` has to mean "no fixed viewport", not "no explicit size". Resolving it
     * through detection pinned modern web apps — including one declaring adaptive with
     * `orientation: portrait-primary` — to a 240 x 320 facade, so their pages laid out at
     * quarter width and were scaled back up.
     */
    @Test fun adaptiveOptsOutEvenWithAPortraitOrientation() {
        withTempRoot { root ->
            File(root, "index.html").writeText("<canvas width=\"240\" height=\"320\"></canvas>")
            assertNull(
                LegacyViewportDetector.resolve(
                    root,
                    "portrait",
                    """{"name":"Web app","kai_runtime":{"viewport_profile":"adaptive"}}"""
                )
            )
        }
    }

    @Test fun browserPermissionDefaultsToAdaptive() {
        withTempRoot { root ->
            File(root, "index.html").writeText("<canvas width=\"240\" height=\"320\"></canvas>")
            assertNull(
                LegacyViewportDetector.resolve(
                    root, "portrait", """{"name":"Browser"}""", listOf("browser", "systemXHR")
                )
            )
        }
    }

    @Test fun explicitLegacyBeatsTheBrowserPermissionDefault() {
        withTempRoot { root ->
            File(root, "index.html").writeText("<canvas width=\"320\" height=\"240\"></canvas>")
            val spec = LegacyViewportDetector.resolve(
                root,
                null,
                """{"kai_runtime":{"viewport_profile":"legacy"}}""",
                listOf("browser")
            )
            assertEquals(320, spec?.width)
            assertEquals(240, spec?.height)
        }
    }

    @Test fun explicitSizeWinsOverEverything() {
        withTempRoot { root ->
            val spec = LegacyViewportDetector.resolve(
                root,
                "portrait",
                """{"kai_runtime":{"viewport_width":352,"viewport_height":288}}""",
                listOf("browser")
            )
            assertEquals(352, spec?.width)
            assertEquals(288, spec?.height)
        }
    }

    @Test fun ordinaryPackageStillGetsAFixedViewport() {
        withTempRoot { root ->
            File(root, "index.html").writeText("<canvas width=\"320\" height=\"240\"></canvas>")
            val spec = LegacyViewportDetector.resolve(root, null, """{"name":"Game"}""")
            assertEquals(320, spec?.width)
            assertEquals(240, spec?.height)
        }
    }

    private fun withTempRoot(block: (File) -> Unit) {
        val root = createTempDirectory("kai-viewport-").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}

package com.kaios.runner.compatibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The identity a package browses with is a user-facing choice, so the precedence between
 * a manifest declaration, the global setting and the automatic rule has to be exact.
 */
class UserAgentModeTest {

    private val kaios = CompatibilityProfiles.KAIOS_2X

    @Test fun kaiosModeKeepsTheLightweightIdentityEvenWhenBrowsing() {
        // This is the case the user asked for: a browser that still gets the
        // feature-phone build of a site.
        val agent = CompatibilityProfiles.resolveUserAgent(kaios, UserAgentMode.KAIOS, isBrowsing = true)
        assertEquals(kaios.userAgent, agent)
        assertTrue(agent.contains("KAIOS/2.5"))
    }

    @Test fun modernModeAlwaysReportsACurrentEngine() {
        assertEquals(
            CompatibilityProfiles.BROWSING_USER_AGENT,
            CompatibilityProfiles.resolveUserAgent(kaios, UserAgentMode.MODERN, isBrowsing = false)
        )
    }

    @Test fun desktopModeReportsADesktopEngine() {
        val agent = CompatibilityProfiles.resolveUserAgent(kaios, UserAgentMode.DESKTOP, isBrowsing = true)
        assertTrue(agent.contains("X11"))
        assertTrue(!agent.contains("Mobile"))
    }

    @Test fun autoLeavesAPackagedKaiosAppAlone() {
        // A packaged app with a fixed viewport often checks for KAIOS in the string.
        assertEquals(
            kaios.userAgent,
            CompatibilityProfiles.resolveUserAgent(kaios, UserAgentMode.AUTO, isBrowsing = false)
        )
    }

    @Test fun autoModernisesOnlyBrowsingPackages() {
        assertEquals(
            CompatibilityProfiles.BROWSING_USER_AGENT,
            CompatibilityProfiles.resolveUserAgent(kaios, UserAgentMode.AUTO, isBrowsing = true)
        )
    }

    @Test fun aLiteralAgentBeatsEveryMode() {
        val literal = "Mozilla/5.0 (Mobile; rv:48.0) Gecko/48.0 Firefox/48.0 KAIOS/2.5 Custom"
        UserAgentMode.entries.forEach { mode ->
            assertEquals(
                literal,
                CompatibilityProfiles.resolveUserAgent(kaios, mode, isBrowsing = true, literalUserAgent = literal)
            )
        }
    }

    @Test fun manifestCanRequestKaios() {
        val declared = UserAgentMode.fromManifest("""{"kai_runtime":{"user_agent":"kaios"}}""")
        assertEquals(UserAgentMode.KAIOS, declared?.first)
        assertNull(declared?.second)
    }

    @Test fun manifestCanPinAnExactString() {
        val declared = UserAgentMode.fromManifest("""{"kai_runtime":{"user_agent":"MyAgent/1.0"}}""")
        assertEquals(UserAgentMode.AUTO, declared?.first)
        assertEquals("MyAgent/1.0", declared?.second)
    }

    @Test fun manifestWithoutADeclarationSaysNothing() {
        assertNull(UserAgentMode.fromManifest("""{"name":"App"}"""))
        assertNull(UserAgentMode.fromManifest("""{"kai_runtime":{"viewport_profile":"adaptive"}}"""))
        assertNull(UserAgentMode.fromManifest("not json"))
    }

    @Test fun unknownModeIdsFallBackToAutomatic() {
        assertEquals(UserAgentMode.AUTO, UserAgentMode.fromId(null))
        assertEquals(UserAgentMode.AUTO, UserAgentMode.fromId("nonsense"))
        assertEquals(UserAgentMode.KAIOS, UserAgentMode.fromId("KaiOS"))
    }

    /**
     * "auto" is deliberately not a profile id: the launch path calls
     * CompatibilityProfiles.fromId() on the saved global setting and relies on null to mean
     * "use the app's own profile". If it ever resolved, the per-app picker would be dead.
     */
    @Test fun theAutomaticProfileSentinelDoesNotResolve() {
        assertNull(CompatibilityProfiles.fromId("auto"))
    }

    @Test fun everyProfileIsStillSelectable() {
        listOf("kaios_2x", "kaios_3x", "kaios_4x", "generic_web").forEach { id ->
            assertEquals(id, CompatibilityProfiles.fromId(id)?.id)
        }
    }
}

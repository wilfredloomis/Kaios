package com.kaios.runner.compatibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A package with no fixed viewport browses the live web, so it must not announce the
 * Firefox version KaiOS shipped. Sites feature-detect on the claimed version, and Firefox
 * 48 is old enough to be routed to a degraded or unsupported path.
 */
class BrowsingUserAgentTest {

    @Test fun kaiosProfilesStillClaimTheirPlatform() {
        // Packaged KaiOS apps genuinely check for this, so it must not change.
        assertTrue(CompatibilityProfiles.KAIOS_2X.userAgent.contains("KAIOS/2.5"))
        assertTrue(CompatibilityProfiles.KAIOS_3X.userAgent.contains("KAIOS/3.0"))
    }

    @Test fun browsingDropsTheLegacyKaiosIdentity() {
        val browsing = CompatibilityProfiles.forBrowsing(CompatibilityProfiles.KAIOS_2X)
        assertFalse(browsing.userAgent.contains("KAIOS"))
        assertFalse(browsing.userAgent.contains("Firefox/48"))
        assertTrue(browsing.userAgent.contains("Firefox/152"))
    }

    @Test fun browsingKeepsEverythingElseAboutTheProfile() {
        val base = CompatibilityProfiles.KAIOS_3X
        val browsing = CompatibilityProfiles.forBrowsing(base)
        assertEquals(base.id, browsing.id)
        assertEquals(base.screenWidth, browsing.screenWidth)
        assertEquals(base.screenHeight, browsing.screenHeight)
        assertEquals(base.keyboardMode, browsing.keyboardMode)
    }

    @Test fun theBrowsingAgentLooksLikeAMobileBrowser() {
        val agent = CompatibilityProfiles.BROWSING_USER_AGENT
        assertTrue(agent.startsWith("Mozilla/5.0"))
        assertTrue(agent.contains("Mobile"))
        assertTrue(agent.contains("Gecko"))
    }
}

package com.kaios.runner.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A packaged app is served from `http://127.0.0.1:<port>`, so it is cross-origin with every
 * remote site. `SAMEORIGIN` is therefore just as fatal as `DENY` here — the case that made
 * BBC News load as a blank frame with nothing in page JavaScript able to explain why.
 */
class FrameabilityTest {

    @Test fun plainPageWithNoHeadersIsFrameable() {
        assertTrue(LoopbackServer.isFrameable(null, null))
        assertTrue(LoopbackServer.isFrameable("", ""))
    }

    @Test fun sameOriginIsRefusedBecauseTheAppIsAlwaysCrossOrigin() {
        assertFalse(LoopbackServer.isFrameable("SAMEORIGIN", null))
        assertFalse(LoopbackServer.isFrameable("sameorigin", null))
    }

    @Test fun denyIsRefused() {
        assertFalse(LoopbackServer.isFrameable("DENY", null))
        assertFalse(LoopbackServer.isFrameable("deny", ""))
    }

    @Test fun obsoleteAllowFromIsRefused() {
        // ALLOW-FROM can only name a fixed origin, never a port assigned at launch.
        assertFalse(LoopbackServer.isFrameable("ALLOW-FROM https://example.com", null))
    }

    @Test fun cspFrameAncestorsNoneIsRefused() {
        assertFalse(LoopbackServer.isFrameable(null, "frame-ancestors 'none'"))
        assertFalse(LoopbackServer.isFrameable(null, "default-src 'self'; frame-ancestors 'none';"))
    }

    @Test fun cspFrameAncestorsSelfIsRefused() {
        assertFalse(LoopbackServer.isFrameable(null, "frame-ancestors 'self'"))
        assertFalse(LoopbackServer.isFrameable(null, "frame-ancestors https://example.com"))
    }

    @Test fun cspWildcardIsAllowed() {
        assertTrue(LoopbackServer.isFrameable(null, "frame-ancestors *"))
        assertTrue(LoopbackServer.isFrameable(null, "default-src 'self'; frame-ancestors *"))
    }

    @Test fun cspNamingLoopbackIsAllowed() {
        assertTrue(LoopbackServer.isFrameable(null, "frame-ancestors http://127.0.0.1:8080"))
        assertTrue(LoopbackServer.isFrameable(null, "frame-ancestors http://localhost:*"))
    }

    @Test fun cspWithoutFrameAncestorsDoesNotBlock() {
        assertTrue(LoopbackServer.isFrameable(null, "default-src 'self'; script-src 'unsafe-inline'"))
    }

    @Test fun xFrameOptionsWinsOverAPermissiveCsp() {
        assertFalse(LoopbackServer.isFrameable("DENY", "frame-ancestors *"))
    }

    @Test fun theHeadersThatActuallyBlockedBbcNews() {
        // Reproduces the combination captured in the device log.
        assertFalse(LoopbackServer.isFrameable("sameorigin", null))
    }
}

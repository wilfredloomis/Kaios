package com.kaios.runner.services

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The FM band is expressed in MHz by `navigator.mozFMRadio` and in kHz by both the
 * platform HAL and the vendor tuners, so every tune request crosses that boundary twice.
 * An off-by-a-factor here silently mistunes the radio, which is hard to spot on a device.
 */
class FmRadioFrequencyTest {

    @Test fun convertsBandEdgesBetweenMhzAndKhz() {
        assertEquals(87.5, FmRadioService.khzToMhz(FmRadioService.DEFAULT_LOWER_KHZ), 0.0001)
        assertEquals(108.0, FmRadioService.khzToMhz(FmRadioService.DEFAULT_UPPER_KHZ), 0.0001)
        assertEquals(87_500, FmRadioService.mhzToKhz(87.5))
        assertEquals(108_000, FmRadioService.mhzToKhz(108.0))
    }

    @Test fun roundTripsTypicalStationFrequencies() {
        listOf(87.5, 88.1, 96.3, 100.0, 104.7, 107.9, 108.0).forEach { mhz ->
            assertEquals(mhz, FmRadioService.khzToMhz(FmRadioService.mhzToKhz(mhz)), 0.0001)
        }
    }

    @Test fun reportsOneDecimalPlaceLikeAFeaturePhoneDial() {
        // Tuners report the exact synthesised frequency; the dial shows 0.1 MHz steps.
        assertEquals(96.3, FmRadioService.khzToMhz(96_310), 0.0001)
        assertEquals(96.3, FmRadioService.khzToMhz(96_290), 0.0001)
    }

    @Test fun channelSpacingIsTheStandardHundredKilohertz() {
        assertEquals(0.1, FmRadioService.khzToMhz(FmRadioService.DEFAULT_SPACING_KHZ), 0.0001)
    }
}

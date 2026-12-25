package ch.bojovic.mimizanlab.camera

import android.hardware.camera2.CaptureResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShutterTest {
    @Test fun onlyAutomaticExposureWithFlashNeedsPreflight() {
        for (mode in FlashMode.entries) {
            assertFalse(mode.needsMetering(manual = true, hasFlash = true))
            assertFalse(mode.needsMetering(manual = false, hasFlash = false))
        }
        assertFalse(FlashMode.Off.needsMetering(manual = false, hasFlash = true))
        assertTrue(FlashMode.Auto.needsMetering(manual = false, hasFlash = true))
        assertTrue(FlashMode.On.needsMetering(manual = false, hasFlash = true))
    }

    @Test fun autoInDaylightCanSkipPrecaptureButNotTheTrigger() {
        val meter = FlashMetering()
        assertFalse(meter.ready(null, CaptureResult.CONTROL_AE_STATE_CONVERGED))
        assertFalse(meter.ready(FlashMetering(), CaptureResult.CONTROL_AE_STATE_LOCKED))
        assertTrue(meter.ready(meter, CaptureResult.CONTROL_AE_STATE_CONVERGED))
    }

    @Test fun waitForPreflashToFinish() {
        val meter = FlashMetering()
        assertFalse(meter.ready(meter, CaptureResult.CONTROL_AE_STATE_PRECAPTURE))
        assertFalse(meter.ready(null, CaptureResult.CONTROL_AE_STATE_SEARCHING))
        assertTrue(meter.ready(null, CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED))
    }
}

package ch.bojovic.mimizanlab.engine

import ch.bojovic.mimizanlab.raw.RawMeta
import ch.bojovic.mimizanlab.store.Grade
import ch.bojovic.mimizanlab.store.Peak
import ch.bojovic.mimizanlab.store.PeakMode
import ch.bojovic.mimizanlab.store.Print
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RollTest {
    private fun shot(name: String, time: Long) = Shot(
        name, RawMeta(
            make = "", model = "", width = 2, height = 2, cfa = 0,
            blackTile = DoubleArray(4), whiteLevel = 1023.0, crop = null, tiffOrientation = 1,
            wbGains = null, xyzToCam = null, iso = null, exposureNs = null, fNumber = null,
            focalMm = null, lens = "", cameraId = "", capturedAtEpochMs = time, illuminant = 0,
        ),
        DevelopSettings(), Print(Grade.BASE, Peak(PeakMode.OFF, 1.0, 0.0)), ShotStatus.Cached,
    )

    @Test fun lateScanKeepsNewShotAndItsLiveStatus() {
        val live = shot("MLM_20261225_120005", 5000).copy(status = ShotStatus.Saving)
        val older = shot("MLM_20261225_120001", 1000)
        val other = shot("MLM_20261225_120003", 3000)
        val roll = mergeRoll(listOf(live), listOf(older, live.copy(status = ShotStatus.Cached), other))
        assertSame(live, roll.first())
        assertEquals(listOf(live, other, older), roll)
    }

    @Test fun sameSecondUsesNumericSequenceWhenAlbumHasNoMilliseconds() {
        val stem = "MLM_20261225_120001"
        val shots = listOf(stem, "${stem}_2", "${stem}_10").map { shot(it, 1000) }
        assertEquals(shots.reversed(), mergeRoll(emptyList(), shots))
    }

    @Test fun benchmarkPicksNewestSavedFrameWithoutRequiringDevelopment() {
        val failed = shot("failed", 3000).copy(status = ShotStatus.Failed("save failed"))
        val latest = shot("latest", 2000)
        val roll = listOf(failed, latest, shot("older", 1000))
        assertFalse(roll.rollBusy)
        assertSame(latest, roll.latestBenchmarkShot)
        assertNull(listOf(failed).latestBenchmarkShot)
        assertNull(emptyList<Shot>().latestBenchmarkShot)
    }

    @Test fun benchmarkWaitsForAnyFrameStillInFlight() {
        val latest = shot("latest", 2000)
        for (status in listOf(ShotStatus.Saving, ShotStatus.Queued, ShotStatus.Developing)) {
            assertTrue(listOf(latest, shot("older", 1000).copy(status = status)).rollBusy)
        }
    }
}

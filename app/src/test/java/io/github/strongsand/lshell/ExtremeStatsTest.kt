package io.github.strongsand.lshell

import org.junit.Assert.*
import org.junit.Test

class ExtremeStatsTest {
    private fun run(index: Int, down: Float, up: Float, failure: String? = null,
        downMeasured: Boolean? = true, upMeasured: Boolean? = true) =
        ExtremeRun(index, index * 1_000L, down, up, 20f, 0f, 0f, "CONNECTED", emptyList(), 1_000, 0,
            failure = failure, downloadMeasured = downMeasured, uploadMeasured = upMeasured)
    private fun failed(index: Int) = run(index, 0f, 0f, "synthetic", null, null)
    private fun stats(vararg runs: ExtremeRun) =
        ExtremeStats.from(ExtremeSession(1, runs.size, 0, 9_000, runs.toList()))

    @Test fun failedRoundIsAbsentFromSpeedStatisticsAndStillMeansUnstable() {
        val good = stats(run(1, 100f, 10f), run(2, 104f, 12f))
        val mixed = stats(run(1, 100f, 10f), failed(2), run(3, 104f, 12f))
        assertEquals(102f, mixed.downloadAverage!!, 0f)
        assertEquals(102f, mixed.downloadMedian!!, 0f)
        assertEquals(100f, mixed.downloadMin!!, 0f)
        assertEquals(4f, mixed.downloadRange!!, 0f)
        assertEquals(good.downloadStdDev, mixed.downloadStdDev)
        assertEquals(11f, mixed.uploadAverage!!, 0f)
        assertEquals(10f, mixed.uploadMin!!, 0f)
        assertEquals(ExtremeStabilityGrade.EXCELLENT, good.quality)
        assertEquals(ExtremeStabilityGrade.UNSTABLE, mixed.quality)
        assertEquals(R.string.test_quality_unstable, ExtremeTestNotificationModel.qualityLabel(mixed))
    }

    @Test fun sessionWithOnlyFailuresHasNoSpeedAtAll() {
        val none = stats(failed(1), failed(2))
        listOf(none.downloadAverage, none.downloadMedian, none.downloadMin, none.downloadMax, none.downloadRange,
            none.downloadStdDev, none.uploadAverage, none.uploadMedian, none.uploadMin, none.uploadMax).forEach(::assertNull)
        assertEquals(ExtremeStabilityGrade.UNSTABLE, none.quality)
    }

    @Test fun measuredZeroIsARealResult() {
        val zero = stats(run(1, 0f, 10f), run(2, 100f, 10f))
        assertEquals(0f, zero.downloadMin!!, 0f)
        assertEquals(50f, zero.downloadAverage!!, 0f)
        assertEquals(ExtremeStabilityGrade.UNSTABLE, zero.quality)
    }

    @Test fun unmeasuredDirectionDoesNotLowerTheOtherRounds() {
        val partial = stats(run(1, 100f, 0f, upMeasured = false), run(2, 100f, 20f))
        assertEquals(20f, partial.uploadAverage!!, 0f)
        assertEquals(20f, partial.uploadMin!!, 0f)
        assertEquals(ExtremeStabilityGrade.EXCELLENT, partial.quality)
    }

    @Test fun outagePeriodNeedsEnoughMonitoringBeforeClaimingNoOutages() {
        assertFalse(outageCoverageSufficient(0, 0, 1_000))
        assertFalse(outageCoverageSufficient(399, 0, 1_000))
        assertTrue(outageCoverageSufficient(400, 0, 1_000))
        assertFalse(outageCoverageSufficient(0, 5, 5))
    }
}

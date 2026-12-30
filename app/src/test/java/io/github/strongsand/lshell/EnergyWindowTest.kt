package io.github.strongsand.lshell

import io.github.strongsand.lshell.beacon.BeaconSampleSource
import io.github.strongsand.lshell.core.data.TerminalHistoryKey
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class EnergyWindowTest {
    private val start = 1_800_000_000_000L
    private fun minutes(value: Int) = value * 60_000L

    /** One native row per second; null leaves the second without a row. */
    private fun rows(seconds: IntRange, watts: (Int) -> Float?) = seconds.mapNotNull { second ->
        watts(second)?.let { native(second, it) }
    }
    private fun native(second: Int, watts: Float?, boot: Long = 1) = HistoryEntry(start + second * 1_000L,
        "terminal_history", "", downloadMbps = 1f, powerWatts = watts,
        historyKey = TerminalHistoryKey(boot, 10_000L + second))
    private fun beacon(second: Int, watts: Float?) = HistoryEntry(start + second * 1_000L, "beacon_history", "",
        powerWatts = watts, source = BeaconSampleSource.BEACON)
    private fun usage(rows: List<HistoryEntry>, windowMs: Long) =
        EnergyWindowCalculator.calculate(rows, start, start + windowMs)

    @Test fun constantPowerIsExactInEveryPreset() {
        for (window in EnergyWindow.presets) {
            val result = usage(rows(0 until window * 60) { 60f }, minutes(window))
            assertEquals("$window min", window.toDouble(), result.wattHours!!, 1e-6)
            assertEquals(60.0, result.averageWatts!!, 1e-9)
            assertEquals(60.0, result.minimumWatts!!, 0.0)
            assertEquals(60.0, result.peakWatts!!, 0.0)
            assertEquals(minutes(window), result.measuredMs)
            assertEquals(100.0, result.coveragePercent, 0.0)
            assertFalse(result.partial)
        }
    }

    @Test fun variablePowerIsTheSumOfEachMeasuredSecond() {
        val result = usage(rows(0 until 300) { 30f + it % 60 }, minutes(5))
        assertEquals((0 until 300).sumOf { 30.0 + it % 60 } / 3_600, result.wattHours!!, 1e-9)
        assertEquals(59.5, result.averageWatts!!, 1e-9)
        assertEquals(30.0, result.minimumWatts!!, 0.0)
        assertEquals(89.0, result.peakWatts!!, 0.0)
        assertEquals(start + 59_000L, result.peakAt)
    }

    @Test fun gapAddsNoEnergyAndLowersCoverageOnly() {
        // Two minutes missing between high readings: bridging them would report 10 Wh.
        val result = usage(rows(0 until 300) { if (it in 60 until 180) null else 120f }, minutes(5))
        assertEquals(6.0, result.wattHours!!, 1e-9)
        assertEquals(120.0, result.averageWatts!!, 1e-9)
        assertEquals(180_000L, result.measuredMs)
        assertEquals(60.0, result.coveragePercent, 1e-9)
        assertTrue(result.partial)
        assertTrue(result.series.plot.any { it.value == null })
    }

    @Test fun singleMissingSecondIsNotBridged() {
        val result = usage(rows(0 until 300) { if (it == 100) null else 36f }, minutes(5))
        assertEquals(299_000L, result.measuredMs)
        assertEquals(36.0 * 299 / 3_600, result.wattHours!!, 1e-9)
    }

    @Test fun missingAndInvalidPowerAreNeverZero() {
        val invalid = listOf(null, Float.NaN, Float.POSITIVE_INFINITY, -5f)
        val result = usage((0 until 300).map { native(it, if (it < 200) 50f else invalid[it % 4]) }, minutes(5))
        assertEquals(50.0, result.averageWatts!!, 1e-9)
        assertEquals(50.0, result.minimumWatts!!, 0.0)
        assertEquals(200_000L, result.measuredMs)
    }

    @Test fun measuredZeroIsAReading() {
        val result = usage(rows(0 until 300) { if (it < 150) 0f else 40f }, minutes(5))
        assertEquals(0.0, result.minimumWatts!!, 0.0)
        assertEquals(20.0, result.averageWatts!!, 1e-9)
        assertEquals(100.0, result.coveragePercent, 0.0)
        assertEquals(0.0, usage(rows(0 until 300) { 0f }, minutes(5)).wattHours!!, 0.0)
    }

    @Test fun emptyWindowHasNoFigures() {
        val old = rows(-3_600 until -600) { 50f }
        val withoutPower = (0 until 300).map { native(it, null) }
        for (rows in listOf(emptyList(), old, withoutPower)) {
            val result = usage(rows, minutes(5))
            assertNull(result.wattHours); assertNull(result.averageWatts); assertNull(result.minimumWatts)
            assertNull(result.peakWatts); assertNull(result.peakAt)
            assertEquals(0L, result.measuredMs)
            assertEquals(0.0, result.coveragePercent, 0.0)
        }
    }

    @Test fun onlyReadingsInsideTheWindowCount() {
        val day = rows(-7_200 until 300) { if (it < 0) 200f else 60f }
        val short = usage(day, minutes(5))
        assertEquals(5.0, short.wattHours!!, 1e-9)
        assertEquals(60.0, short.peakWatts!!, 0.0)
        val long = EnergyWindowCalculator.calculate(day, start + minutes(5) - minutes(1_440), start + minutes(5))
        assertEquals(405.0, long.wattHours!!, 1e-9)
        assertEquals(7_500_000L, long.measuredMs)
        assertTrue(long.partial)
    }

    @Test fun beaconReadingHoldsForItsOwnSupportOnly() {
        // Five seconds each, then a gap; an explicit row without power ends the previous reading.
        val result = usage(listOf(beacon(0, 72f), beacon(5, 72f), beacon(60, 72f), beacon(62, null)), minutes(5))
        assertEquals(12_000L, result.measuredMs)
        assertEquals(72.0 * 12 / 3_600, result.wattHours!!, 1e-9)
    }

    @Test fun readingBeforeTheWindowCountsOnlyInside() {
        val result = usage(listOf(beacon(-3, 72f)), minutes(5))
        assertEquals(2_000L, result.measuredMs)
        assertEquals(start, result.peakAt)
    }

    @Test fun statusPollWithoutPowerDoesNotCutAReading() {
        val poll = HistoryEntry(start + 2_000L, "reading", "", downloadMbps = 5f)
        assertEquals(5_000L, usage(listOf(beacon(0, 40f), poll), minutes(5)).measuredMs)
    }

    @Test fun duplicatedSourcesCountASecondOnce() {
        val phone = rows(0 until 300) { 60f }
        assertEquals(5.0, usage(phone + (0 until 300 step 5).map { beacon(it, 90f) }, minutes(5)).wattHours!!, 1e-9)
    }

    @Test fun customWindowStaysInsideOneDay() {
        assertEquals(45, EnergyWindow.customMinutes("45", hours = false))
        assertEquals(180, EnergyWindow.customMinutes(" 3 ", hours = true))
        assertEquals(1_440, EnergyWindow.customMinutes("24", hours = true))
        for (text in listOf("", "0", "-5", "1.5", "abc", "1441", "99999"))
            assertNull(text, EnergyWindow.customMinutes(text, hours = false))
        assertNull(EnergyWindow.customMinutes("25", hours = true))
    }

    @Test fun amountsAndCoverageDoNotRoundUpToTheNextUnitOrToComplete() {
        assertEquals("3.33 Wh", energyAmount(3.333, Locale.US))
        assertEquals("10.0 Wh", energyAmount(9.996, Locale.US))
        assertEquals("999.9 Wh", energyAmount(999.94, Locale.US))
        assertEquals("1.00 kWh", energyAmount(999.96, Locale.US))
        assertEquals("1,25 kWh", energyAmount(1_250.0, Locale.forLanguageTag("pt-BR")))
        assertEquals("99%", energyCoverage(99.99))
        assertEquals("<1%", energyCoverage(0.2))
        assertEquals("100%", energyCoverage(100.0))
    }
}

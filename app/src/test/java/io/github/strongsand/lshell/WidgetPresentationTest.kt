package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.model.DishySnapshot
import io.github.strongsand.lshell.core.model.LatencyStats
import io.github.strongsand.lshell.core.model.ThroughputStats
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient.ObstructionMapReading
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class WidgetPresentationTest {
    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val brazil = Locale.forLanguageTag("pt-BR")
    private fun at(day: Int, hour: Int, minute: Int) =
        LocalDateTime.of(2026, 12, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    // ---- Obstruction

    @Test fun obstructionUsesTheSameLimitsAsTheAntennaScreen() {
        assertEquals(ObstructionLevel.CLEAR, obstructionLevel(0f))
        assertEquals(ObstructionLevel.CLEAR, obstructionLevel(.99f))
        assertEquals(ObstructionLevel.CAUTION, obstructionLevel(1f))
        assertEquals(ObstructionLevel.CAUTION, obstructionLevel(4.99f))
        assertEquals(ObstructionLevel.HIGH, obstructionLevel(5f))
        assertEquals(ObstructionLevel.HIGH, obstructionLevel(8.4f))
        assertEquals(ObstructionLevel.CRITICAL, obstructionLevel(10f))
    }

    @Test fun missingObstructionIsNeverClassifiedAsAClearSky() {
        listOf(null, Float.NaN, Float.POSITIVE_INFINITY, -1f, 101f).forEach { assertNull(obstructionLevel(it)) }
    }

    @Test fun blockedSideFollowsTheCompassAndStaysUnknownWithoutADominantSide() {
        fun blocked(east: Float, north: Float) = RevealSkyPoint(east, north, 0f, SkyCellClass.BLOCKED)
        assertEquals(0, blockedSector(listOf(blocked(0f, .8f))))
        assertEquals(2, blockedSector(listOf(blocked(.8f, .1f), blocked(.8f, -.1f))))
        assertEquals(3, blockedSector(listOf(blocked(.5f, -.5f))))
        assertEquals(6, blockedSector(listOf(blocked(-.8f, 0f))))
        assertEquals(0, blockedSector(listOf(blocked(-.05f, .8f))))
        assertNull(blockedSector(listOf(blocked(.8f, 0f), blocked(-.8f, 0f))))
        assertNull(blockedSector(listOf(RevealSkyPoint(.8f, 0f, 0f, SkyCellClass.CLEAR))))
        assertNull(blockedSector(emptyList()))
    }

    @Test fun obstructionLayoutFollowsTheUsableSizeAndTheFont() {
        assertEquals(ObstructionWidgetLayout.RING, obstructionWidgetLayout(160f, 180f))
        assertEquals(ObstructionWidgetLayout.RING, obstructionWidgetLayout(180f, 400f))
        assertEquals(ObstructionWidgetLayout.WIDE, obstructionWidgetLayout(360f, 180f))
        assertEquals(ObstructionWidgetLayout.LARGE, obstructionWidgetLayout(360f, 400f))
        assertEquals(ObstructionWidgetLayout.LARGE, obstructionWidgetLayout(300f, 260f))
        assertEquals(ObstructionWidgetLayout.WIDE, obstructionWidgetLayout(300f, 260f, 1.5f))
    }

    @Test fun invalidGridsAreRejected() {
        assertFalse(validSkyGrid(0, 0, emptyList()))
        assertFalse(validSkyGrid(3, 3, List(8) { 1f }))
        assertFalse(validSkyGrid(Int.MAX_VALUE, Int.MAX_VALUE, emptyList()))
        assertTrue(validSkyGrid(3, 3, List(9) { 1f }))
    }

    @Test fun savedMapKeepsUnreadCellsOrientationAndTime() {
        val cells = listOf(-1f, 1f, 0f, .5f, Float.NaN, 1f)
        val original = WidgetSkyMap(ObstructionMapReading(2, 3, cells, 80f, ObstructionMapReading.ReferenceFrame.USER_TERMINAL), 12.5f, now)
        val bytes = ByteArrayOutputStream().also { writeSkyMap(it, original) }.toByteArray()
        val copy = readSkyMap(ByteArrayInputStream(bytes))!!
        assertEquals(original.at, copy.at)
        assertEquals(12.5f, copy.azimuth!!, 0f)
        assertEquals(cells, copy.map.usableFractions)
        assertEquals(original.map.referenceFrame, copy.map.referenceFrame)
        assertTrue(copy.oriented)
        assertNull(readSkyMap(ByteArrayInputStream(bytes.clone().also { it[3] = 9 })))
        assertFalse(original.copy(azimuth = null).oriented)
    }

    @Test fun everySurveyedAreaOfTheDishMapReachesTheWidget() {
        val side = 41
        val cells = List(side * side) { index ->
            when (index % side) { in 0..9 -> -1f; in 10..20 -> 1f; in 21..30 -> .8f; else -> 0f }
        }
        for (frame in listOf(ObstructionMapReading.ReferenceFrame.EARTH, ObstructionMapReading.ReferenceFrame.USER_TERMINAL)) {
            val bytes = ByteArrayOutputStream().also {
                writeSkyMap(it, WidgetSkyMap(ObstructionMapReading(side, side, cells, 80f, frame), 30f, now)) }.toByteArray()
            val drawn = readSkyMap(ByteArrayInputStream(bytes))!!.cells()
            // Same call as ObstructionMapCard, so both show the same areas in the same places.
            assertEquals(ObstructionRevealPolicy.cells(side, side, cells,
                frame == ObstructionMapReading.ReferenceFrame.USER_TERMINAL, 30f), drawn)
            assertEquals(SkyCellClass.entries.toSet(), drawn.map { it.kind }.toSet())
            assertTrue(drawn.all { it.east in -1.01f..1.01f && it.north in -1.01f..1.01f })
        }
    }

    // ---- Starlink now

    @Test fun aDishAnswerFillsDownloadAndUpload() {
        val snapshot = DishySnapshot(timestamp = now, state = DishState.CONNECTED,
            throughput = ThroughputStats(downlinkBps = 245_800_000f, uplinkBps = 21_400_000f),
            latency = LatencyStats(popPingLatencyMs = 27f))
        val reading = WidgetCache().withSnapshot(snapshot).reading!!
        assertEquals("246", widgetNumber(reading.downloadMbps, brazil))
        assertEquals("21,4", widgetNumber(reading.uploadMbps, brazil))
        assertEquals("27", widgetWhole(reading.latencyMs, brazil))
        // Missing latency is not zero, and a dish without traffic really measured zero.
        val idle = WidgetCache().withSnapshot(DishySnapshot(timestamp = now, state = DishState.CONNECTED)).reading!!
        assertNull(idle.latencyMs)
        assertEquals("0,0", widgetNumber(idle.downloadMbps, brazil))
    }

    @Test fun nowKeepsTitleValueAndUnitOfEveryMetricAtAnySize() {
        for (scale in listOf(1f, 1.15f, 1.3f)) for (width in 180..420 step 10) for (height in 110..400 step 5) {
            val layout = nowWidgetLayout(width.toFloat(), height.toFloat(), scale, "Download", "21,4")
            assertTrue("$width x $height @$scale", layout.tileHeight(height.toFloat(), scale) >= layout.tiles.height(scale))
            if (layout.tiles != NowTiles.ROWS) assertTrue("$width x $height @$scale", widgetTextWidth("Download", layout.tiles.title, scale) <=
                layout.slot(width.toFloat()) - layout.textInset(width.toFloat()) * 2f)
        }
    }

    @Test fun nowFollowsTheDesignIn4x2AndStepsDownWithTheHeight() {
        fun tiles(width: Float, height: Float, scale: Float = 1f) = nowWidgetLayout(width, height, scale, "Download", "21,4")
        assertEquals(NowWidgetLayout(NowTiles.FULL, true, 16f, 18, 12f), tiles(360f, 180f))
        assertEquals(NowTiles.MEDIUM, tiles(340f, 150f).tiles)
        assertEquals(NowTiles.SMALL, tiles(320f, 130f).tiles)
        assertEquals(NowTiles.ROWS, tiles(180f, 110f).tiles)
        assertTrue(tiles(180f, 110f).header)
        // A landscape strip gives up the header, never the metrics.
        assertFalse(tiles(500f, 90f).header)
        assertEquals(NowTiles.SMALL, tiles(500f, 90f).tiles)
    }

    // ---- Connection states

    @Test fun offlineIsAnAnswerFromTheDishAndOutOfRangeIsTheLackOfOne() {
        assertEquals(WidgetDishStatus.OFFLINE, widgetDishStatus(now - minute, false, null, true, now))
        assertEquals(WidgetDishStatus.OUT_OF_RANGE, widgetDishStatus(now - 5 * minute, true, now, true, now))
        // Losing contact during an outage does not prove that the outage continues.
        assertEquals(WidgetDishStatus.OUT_OF_RANGE, widgetDishStatus(now - 5 * minute, false, now, true, now))
        assertEquals(WidgetDishStatus.CONNECTED, widgetDishStatus(now - minute, true, null, true, now))
        // A single lost poll keeps the reading made seconds before.
        assertEquals(WidgetDishStatus.CONNECTED, widgetDishStatus(now - 5_000L, true, now, true, now))
        // Contact returned after the failure.
        assertEquals(WidgetDishStatus.CONNECTED, widgetDishStatus(now, true, now - minute, true, now))
    }

    @Test fun firstRunNeverPretendsToHaveAReading() {
        assertEquals(WidgetDishStatus.LOADING, widgetDishStatus(null, false, null, false, now))
        assertEquals(WidgetDishStatus.NOT_CONFIGURED, widgetDishStatus(null, false, now, false, now))
        assertEquals(WidgetDishStatus.NO_DATA, widgetDishStatus(null, true, null, true, now))
        assertEquals(WidgetDishStatus.OUT_OF_RANGE, widgetDishStatus(null, true, now, true, now))
    }

    @Test fun readingIsStaleOnlyAfterThirtyMinutes() {
        assertEquals(WidgetDishStatus.CONNECTED, widgetDishStatus(now - 30 * minute, true, null, true, now))
        assertEquals(WidgetDishStatus.STALE, widgetDishStatus(now - 30 * minute - 1, true, null, true, now))
        // An old outage must not look like a current one.
        assertEquals(WidgetDishStatus.STALE, widgetDishStatus(now - 31 * minute, false, null, true, now))
        // The phone's clock moved back: the age is unknown.
        assertEquals(WidgetDishStatus.STALE, widgetDishStatus(now + 10 * minute, true, null, true, now))
    }

    @Test fun offlineSinceNeedsContinuityOrProof() {
        assertNull(widgetOfflineSince(DishState.CONNECTED, now, now - 1, now - minute))
        assertEquals(now, widgetOfflineSince(DishState.SEARCHING, now, null, null))
        assertEquals(now - 4 * minute, widgetOfflineSince(DishState.SEARCHING, now, now - 2_000, now - 4 * minute))
        // Nothing was observed in between, so the older start is not reused.
        assertEquals(now, widgetOfflineSince(DishState.SEARCHING, now, now - 20 * minute, now - 24 * minute))
        assertEquals(now - 9 * minute, widgetOfflineSince(DishState.SEARCHING, now, null, null, now - 9 * minute))
    }

    // ---- Time and numbers

    @Test fun clockShowsTheTimeAndAddsTheDateOnAnotherDay() {
        val reading = at(28, 9, 40)
        assertEquals("09:40", widgetClock(reading, at(28, 13, 10), "dd/MM", brazil, zone))
        assertEquals("28/12 09:40", widgetClock(reading, at(29, 9, 41), "dd/MM", brazil, zone))
        assertEquals("Dec 28 09:40", widgetClock(reading, at(29, 9, 41), "MMM d", Locale.US, zone))
        // Midnight changes the day even when only two minutes have passed.
        assertEquals("28/12 23:59", widgetClock(at(28, 23, 59), at(29, 0, 1), "dd/MM", brazil, zone))
        assertFalse(widgetSameDay(at(28, 23, 59), at(29, 0, 1), zone))
    }

    @Test fun numbersFollowTheLocaleAndMissingIsNotZero() {
        assertEquals("0,1%", widgetPercent(.1f, brazil))
        assertEquals("0.1%", widgetPercent(.1f, Locale.US))
        assertEquals("12%", widgetPercent(12f, brazil))
        assertEquals("18,4", widgetNumber(18.4f, brazil))
        assertEquals("245", widgetNumber(245.2f, brazil))
        assertEquals("0,0", widgetNumber(0f, brazil))
        listOf(null, Float.NaN, -1f).forEach {
            assertEquals("—", widgetNumber(it, brazil))
            assertEquals("—", widgetWhole(it, brazil))
        }
    }

    @Test fun headlinesShrinkOnlyWhenTheSlotIsNarrow() {
        assertEquals(30, widgetHeadlineSize("20", 90f, 1f, 30))
        assertTrue(widgetHeadlineSize("245,8", 60f, 1.5f, 30) < 30)
        assertTrue(widgetHeadlineSize("123456789", 1f, 2f, 30) >= 12)
    }

    // ---- Updates

    @Test fun automaticUpdatesHappenAtMostOncePerMinute() {
        val throttle = WidgetThrottle()
        assertEquals(0L, throttle.remaining(0L))
        throttle.mark(0L)
        assertEquals(60_000L, throttle.remaining(0L))
        assertEquals(58_000L, throttle.remaining(2_000L))
        assertEquals(1L, throttle.remaining(59_999L))
        assertEquals(0L, throttle.remaining(60_000L))
        assertEquals(0L, throttle.remaining(500_000L))
    }

    @Test fun bitmapsStayInsideTheRemoteViewsBudget() {
        val width = 1080; val height = 2400
        for (side in listOf(300, 1080, 2400, 4000)) {
            val scale = widgetBitmapScale(side, side, 3, width, height)
            val bytes = (side * scale).toDouble() * (side * scale) * 4 * 3 * 2
            assertTrue("$side", bytes <= width.toDouble() * height * 4 * 1.5)
        }
        assertEquals(1f, widgetBitmapScale(300, 300, 3, width, height), 0f)
        assertEquals(1f, widgetBitmapScale(0, 300, 3, width, height), 0f)
    }

    @Test fun powerTraceKeepsGapsInsteadOfFillingThemWithZero() {
        val trace = powerTrace(listOf(0L to 10f, 5L to 20f, 35L to 30f, 40L to Float.NaN, 100L to 50f), 0L, 100L, 10)
        assertEquals(10, trace.size)
        assertEquals(15f, trace[0]!!, 0f)
        assertNull(trace[1])
        assertEquals(30f, trace[3]!!, 0f)
        assertNull(trace[4])
        assertNull(trace[9])
        assertTrue(powerTrace(emptyList(), 0L, 100L, 10).all { it == null })
        assertTrue(powerTrace(emptyList(), 100L, 100L).isEmpty())
    }

    @Test fun powerScaleShowsTheVariationWithoutExaggeratingNoise() {
        assertNull(powerTraceRange(listOf(null, null)))
        // 30 to 60 W uses the whole height instead of the upper half.
        assertEquals(30f..60f, powerTraceRange(listOf(30f, null, 60f)))
        // Half a watt of noise stays small, centered in a range of at least 5 W.
        val calm = powerTraceRange(listOf(20f, 20.5f))!!
        assertEquals(5f, calm.endInclusive - calm.start, .001f)
        assertTrue(calm.start < 20f && calm.endInclusive > 20.5f)
        assertEquals(0f, powerTraceRange(listOf(0f, 1f))!!.start, 0f)
    }

    @Test fun powerLineStaysInsideTheBitmapAndBreaksAtGaps() {
        val runs = powerTraceRuns(listOf(30f, 60f, null, 45f, null, 30f, 60f), 140f, 60f, 2f)
        assertEquals(listOf(2, 1, 2), runs.map { it.size })
        runs.flatten().forEach { assertTrue("$it", it.x in 2f..138f && it.y in 2f..58f) }
        assertEquals(TracePoint(2f, 58f), runs[0][0])
        assertEquals(2f, runs[0][1].y, .001f)
        assertEquals(30f, runs[1][0].y, .001f)
        assertTrue(powerTraceRuns(emptyList(), 140f, 60f, 2f).isEmpty())
    }

    @Test fun powerChartFitsBetweenTheTitleAndTheValueIn2x2() {
        val plot = powerPlotHeight(170f, 180f, 18f, 32, false, 1f)
        assertTrue("$plot", plot in 50f..70f)
        for (scale in listOf(1f, 1.3f)) for (height in 110..260 step 10) {
            val chart = powerPlotHeight(170f, height.toFloat(), 18f, 32, true, scale)
            if (chart > 0f) assertTrue(chart + widgetLines(scale, 14, 32, 12) + 36f <= height)
        }
        assertEquals(0f, powerPlotHeight(110f, 110f, 14f, 28, true, 1f), 0f)
    }

    // ---- Beacon

    @Test fun beaconBadgeNeverCallsAMissingCountSynced() {
        assertEquals(BeaconBadge.UNKNOWN, beaconBadge(BeaconSyncPhase.IDLE, true, null))
        assertEquals(BeaconBadge.UNKNOWN, beaconBadge(BeaconSyncPhase.IDLE, false, 0L))
        assertEquals(BeaconBadge.SYNCED, beaconBadge(BeaconSyncPhase.IDLE, true, 0L))
        assertEquals(BeaconBadge.PENDING, beaconBadge(BeaconSyncPhase.IDLE, true, 60L))
        assertEquals(BeaconBadge.PENDING, beaconBadge(BeaconSyncPhase.RUNNING, true, 0L))
        assertEquals(BeaconBadge.SYNCED, beaconBadge(BeaconSyncPhase.SUCCESS, true, 60L))
        assertEquals(BeaconBadge.FAILED, beaconBadge(BeaconSyncPhase.FAILED, true, 0L))
    }

    @Test fun beaconResultGivesWayToANewerCountAndNeverSpinsForever() {
        fun state(phase: BeaconSyncPhase, at: Long?, pendingAt: Long? = null) =
            BeaconWidgetState(configured = true, pending = 0L, pendingAt = pendingAt, phase = phase, phaseAt = at)
        assertEquals(BeaconSyncPhase.IDLE, beaconSyncPhase(BeaconWidgetState(), now))
        assertEquals(BeaconSyncPhase.RUNNING, beaconSyncPhase(state(BeaconSyncPhase.RUNNING, now - minute), now))
        assertEquals(BeaconSyncPhase.FAILED, beaconSyncPhase(state(BeaconSyncPhase.RUNNING, now - 11 * minute), now))
        assertEquals(BeaconSyncPhase.SUCCESS, beaconSyncPhase(state(BeaconSyncPhase.SUCCESS, now - minute, now - minute), now))
        assertEquals(BeaconSyncPhase.IDLE, beaconSyncPhase(state(BeaconSyncPhase.SUCCESS, now - 5 * minute, now), now))
        assertNull(BeaconWidgetState(configured = true).pending)
    }

    // ---- Navigation

    @Test fun eachWidgetOpensItsScreen() {
        fun tab(kind: OrbitWidgetKind) = AppLaunchNavigation.destination(kind.tab, 1, null)
        assertEquals(MainTab.DISH, tab(OrbitWidgetKind.OBSTRUCTION))
        assertEquals(MainTab.HOME, tab(OrbitWidgetKind.NOW))
        assertEquals(MainTab.HISTORY, tab(OrbitWidgetKind.DROPS))
        assertEquals(MainTab.HOME, tab(OrbitWidgetKind.POWER))
        assertEquals(MainTab.HOME, tab(OrbitWidgetKind.SUMMARY))
        assertEquals(MainTab.BEACON, tab(OrbitWidgetKind.BEACON))
    }
}

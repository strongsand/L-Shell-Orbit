package io.github.strongsand.lshell.core.network.grpc

import io.github.strongsand.lshell.core.model.*
import io.github.strongsand.lshell.proto.DishGetStatusResponse
import io.github.strongsand.lshell.proto.DishGetHistoryResponse

object DishyTelemetryMapper {
    /** The terminal can return an event clock that cannot be assigned UTC. */
    fun batteryEvents(history: DishGetHistoryResponse, receivedAt: Long): List<DishBatteryEvent> {
        val oldest = maxOf(1_577_836_800_000L, receivedAt - 30L * 86_400_000L)
        return history.eventLog.eventsList.asSequence().mapNotNull { event ->
            val kind = DishBatteryAlert.fromWire(event.reason) ?: return@mapNotNull null
            val time = event.startTimestampNs / 1_000_000L
            if (time in oldest..receivedAt) DishBatteryEvent(kind, time) else null
        }.distinct().sortedByDescending { it.startEpochMillis }.take(64).toList()
    }

    fun map(proto: DishGetStatusResponse): DishySnapshot {
        // An absent outage denotes CONNECTED in the current dish protocol.
        // Reject empty payloads rather than showing a fabricated connection.
        require(proto.hasDeviceInfo() || proto.hasDeviceState()) { "Resposta da antena sem identificação ou estado." }
        val mappedState = if (!proto.hasOutage()) DishState.CONNECTED else when (proto.outage.cause) {
            io.github.strongsand.lshell.proto.DishOutage.Cause.BOOTING -> DishState.BOOTING
            io.github.strongsand.lshell.proto.DishOutage.Cause.STOWED -> DishState.STOWED
            io.github.strongsand.lshell.proto.DishOutage.Cause.THERMAL_SHUTDOWN -> DishState.THERMAL_SHUTDOWN
            io.github.strongsand.lshell.proto.DishOutage.Cause.NO_SCHEDULE,
            io.github.strongsand.lshell.proto.DishOutage.Cause.SKY_SEARCH -> DishState.SEARCHING
            io.github.strongsand.lshell.proto.DishOutage.Cause.NO_SATS -> DishState.NO_SATS
            io.github.strongsand.lshell.proto.DishOutage.Cause.OBSTRUCTED -> DishState.OBSTRUCTED
            io.github.strongsand.lshell.proto.DishOutage.Cause.NO_DOWNLINK -> DishState.NO_DOWNLINK
            io.github.strongsand.lshell.proto.DishOutage.Cause.NO_PINGS -> DishState.NO_PINGS
            io.github.strongsand.lshell.proto.DishOutage.Cause.ACTUATOR_ACTIVITY -> DishState.ACTUATOR_ACTIVITY
            io.github.strongsand.lshell.proto.DishOutage.Cause.CABLE_TEST -> DishState.CABLE_TEST
            io.github.strongsand.lshell.proto.DishOutage.Cause.SLEEPING -> DishState.SLEEPING
            io.github.strongsand.lshell.proto.DishOutage.Cause.INHIBIT_RF -> DishState.INHIBIT_RF
            else -> DishState.UNKNOWN
        }

        val protoAlerts = proto.alerts
        val alerts = DishAlerts(
            motorsStuck = protoAlerts.motorsStuck,
            thermalThrottle = protoAlerts.thermalThrottle,
            thermalShutdown = protoAlerts.thermalShutdown,
            mastNotNearVertical = protoAlerts.mastNotNearVertical,
            unexpectedLocation = protoAlerts.unexpectedLocation,
            slowEthernetSpeeds = protoAlerts.slowEthernetSpeeds || protoAlerts.slowEthernetSpeeds100,
            installPending = protoAlerts.installPending,
            isHeating = protoAlerts.isHeating,
            powerSaveIdle = protoAlerts.isPowerSaveIdle,
            powerSupplyThermalThrottle = protoAlerts.powerSupplyThermalThrottle,
            noEthernetLink = protoAlerts.noEthernetLink
        )

        val protoObs = proto.obstructionStats
        val obstruction = DishObstruction(
            currentlyObstructed = protoObs.currentlyObstructed,
            fractionObstructed = protoObs.fractionObstructed.finiteNonNegative(),
            timeObstructedSeconds = protoObs.timeObstructed.finiteNonNegative(),
            validSeconds = protoObs.validS.finiteNonNegative(),
            avgProlongedIntervalSeconds = protoObs.avgProlongedObstructionIntervalS.finiteNonNegative(),
            wedgeFractions = emptyList()
        )

        val throughput = ThroughputStats(
            downlinkBps = proto.downlinkThroughputBps.finiteNonNegative(),
            uplinkBps = proto.uplinkThroughputBps.finiteNonNegative()
        )

        val latency = LatencyStats(
            popPingLatencyMs = proto.popPingLatencyMs.finiteNonNegative(),
            popPingDropRate = proto.popPingDropRate.finiteNonNegative().coerceAtMost(1f),
            isSnrAboveNoiseFloor = proto.isSnrAboveNoiseFloor
        )

        val protoDev = proto.deviceInfo
        val deviceInfo = DishDeviceInfo(
            id = protoDev.id ?: "",
            hardwareVersion = protoDev.hardwareVersion ?: "",
            softwareVersion = protoDev.softwareVersion ?: "",
            countryCode = protoDev.countryCode ?: "",
            uptimeSeconds = (proto.deviceState?.uptimeS ?: 0L).coerceAtLeast(0L),
            boresightAzimuthDeg = proto.boresightAzimuthDeg.finiteOrZero(),
            boresightElevationDeg = proto.boresightElevationDeg.finiteOrZero(),
            ethSpeedMbps = proto.ethSpeedMbps.takeIf { it > 0 }
        )

        return DishySnapshot(
            timestamp = System.currentTimeMillis(),
            state = mappedState,
            alerts = alerts,
            obstruction = obstruction,
            throughput = throughput,
            latency = latency,
            deviceInfo = deviceInfo,
            isOnline = true,
            isFromCache = false,
            errorMessage = null,
            signalQuality = DishSignalQuality.fromWire(proto.signalQuality.takeIf { proto.hasSignalQuality() }),
            powerSource = powerSource(proto),
            rebootReason = proto.rebootReason.takeIf { proto.hasRebootReason() },
            powerSave = powerSave(proto)
        )
    }

    /** Separate from [powerSource]: every dish can report it, also without battery or USB-C. */
    private fun powerSave(proto: DishGetStatusResponse): DishPowerSave? {
        val config = proto.config
        if (!config.hasPowerSaveMode() && !config.hasPowerSaveStartMinutes() &&
            !config.hasPowerSaveDurationMinutes()) return null
        return DishPowerSave(
            enabled = config.powerSaveMode.takeIf { config.hasPowerSaveMode() },
            startMinutes = unsigned(config.hasPowerSaveStartMinutes(), config.powerSaveStartMinutes),
            durationMinutes = unsigned(config.hasPowerSaveDurationMinutes(), config.powerSaveDurationMinutes)
        )
    }

    private fun powerSource(proto: DishGetStatusResponse): DishPowerSource? {
        val config = proto.config
        if (!proto.hasPowerSourceStats() && !proto.hasBatteryUtPowerOffRfIdleActive() &&
            !config.hasLossOfExtPowerAutoOffEnabled() && !config.hasLossOfExtPowerAutoOffTimeoutSeconds() &&
            !config.hasNoBurstAutoOffEnabled() && !config.hasNoBurstAutoOffTimeoutSeconds()) return null
        val stats = proto.powerSourceStats
        val supplyIds = stats.powerSourcesValueList
        val battery = stats.batteryStats.takeIf {
            stats.hasBatteryStats() && (it.hasBatteryAttached() || it.hasIsCharging() ||
                it.hasStateOfCharge() || it.hasPowerW() || it.hasTemperatureC() ||
                it.hasTimeToChargeMinutes() || it.hasTimeToEmptyMinutes())
        }?.let {
            val attached = it.batteryAttached.takeIf { _ -> it.hasBatteryAttached() }
            DishBattery(
                attached = attached,
                charging = it.isCharging.takeIf { _ -> attached != false && it.hasIsCharging() },
                stateOfChargeRaw = unsigned(attached != false && it.hasStateOfCharge(), it.stateOfCharge),
                powerWatts = it.powerW.takeIf { v -> attached != false && it.hasPowerW() && v.isFinite() },
                temperatureC = it.temperatureC.takeIf { v -> attached != false && it.hasTemperatureC() && v.isFinite() },
                minutesToCharge = unsigned(attached != false && it.hasTimeToChargeMinutes(), it.timeToChargeMinutes),
                minutesToEmpty = unsigned(attached != false && it.hasTimeToEmptyMinutes(), it.timeToEmptyMinutes)
            )
        }
        val usb = stats.usbcStats.takeIf {
            stats.hasUsbcStats() && (it.hasPowerW() || it.hasMaxPowerW() ||
                it.hasSourceDetected() || it.hasSinkDetected())
        }?.let {
            DishUsbC(
                it.powerW.takeIf { v -> it.hasPowerW() && v.isFinite() },
                it.maxPowerW.takeIf { v -> it.hasMaxPowerW() && v.isFinite() && v >= 0f },
                it.sourceDetected.takeIf { _ -> it.hasSourceDetected() },
                it.sinkDetected.takeIf { _ -> it.hasSinkDetected() }
            )
        }
        if (battery == null && usb == null && supplyIds.isEmpty() &&
            !proto.hasBatteryUtPowerOffRfIdleActive() &&
            !config.hasLossOfExtPowerAutoOffEnabled() && !config.hasLossOfExtPowerAutoOffTimeoutSeconds() &&
            !config.hasNoBurstAutoOffEnabled() && !config.hasNoBurstAutoOffTimeoutSeconds()) return null
        return DishPowerSource(
            supplies = supplyIds.mapNotNull {
                when (it) {
                    1 -> DishSupply.USB_C
                    2 -> DishSupply.BATTERY
                    else -> null
                }
            }.toSet(),
            hasUnknownSupply = supplyIds.any { it != 1 && it != 2 },
            battery = battery,
            usbC = usb,
            rfIdlePowerOffActive = proto.batteryUtPowerOffRfIdleActive.takeIf { proto.hasBatteryUtPowerOffRfIdleActive() },
            externalPowerAutoOff = config.lossOfExtPowerAutoOffEnabled.takeIf { config.hasLossOfExtPowerAutoOffEnabled() },
            externalPowerTimeoutSeconds = unsigned(config.hasLossOfExtPowerAutoOffTimeoutSeconds(), config.lossOfExtPowerAutoOffTimeoutSeconds),
            noBurstAutoOff = config.noBurstAutoOffEnabled.takeIf { config.hasNoBurstAutoOffEnabled() },
            noBurstTimeoutSeconds = unsigned(config.hasNoBurstAutoOffTimeoutSeconds(), config.noBurstAutoOffTimeoutSeconds)
        )
    }

    private fun unsigned(present: Boolean, wire: Int): Long? =
        wire.toUInt().toLong().takeIf { present && it != UInt.MAX_VALUE.toLong() }
}

private fun Float.finiteOrZero(): Float = takeIf { it.isFinite() } ?: 0f
private fun Float.finiteNonNegative(): Float = takeIf { it.isFinite() && it >= 0f } ?: 0f

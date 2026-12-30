package io.github.strongsand.lshell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.strongsand.lshell.core.model.DishBattery
import io.github.strongsand.lshell.core.model.DishModel
import io.github.strongsand.lshell.core.model.DishPowerOff
import io.github.strongsand.lshell.core.model.DishPowerSource
import io.github.strongsand.lshell.core.model.DishSupply
import io.github.strongsand.lshell.core.model.DishSignalQuality
import io.github.strongsand.lshell.core.model.DishySnapshot
import java.text.DateFormat
import java.util.Date
import java.util.Locale

internal fun DishySnapshot.hasFreshSignalStatus(now: Long): Boolean =
    isOnline && !isFromCache && now - timestamp in 0L..10_000L

internal fun DishySnapshot.freshSignalQuality(now: Long): DishSignalQuality? =
    signalQuality.takeIf { hasFreshSignalStatus(now) }

@Composable
internal fun dishSnrText(signal: DishSignalQuality): String = when (signal.raw) {
    0f -> stringResource(R.string.dish_snr_lower_bound)
    1f -> stringResource(R.string.dish_snr_upper_bound)
    else -> stringResource(R.string.dish_snr_value, signal.snrDb)
}

@Composable
internal fun dishSignalPercentText(signal: DishSignalQuality): String {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    return stringResource(R.string.dish_signal_percent_value, formatCurrentMbps(signal.percent, locale))
}

/** Battery and USB-C evidence of a live answer. Null on dishes without that hardware. */
internal fun DishySnapshot.livePowerSource(): DishPowerSource? =
    powerSource.takeIf { isOnline && !isFromCache }?.takeIf { it.reportsBatteryOrUsbC }

/** Short battery text shared by Home, Antenna and Beacon. Null without a battery; never 0% by default. */
@Composable
internal fun dishBatteryValue(battery: DishBattery?): String? {
    if (battery == null || battery.attached == false) return null
    val percent = battery.stateOfChargePercent
    return when {
        percent != null && battery.charging == true -> stringResource(R.string.dish_battery_level_charging, percent)
        percent != null -> stringResource(R.string.dish_battery_charge_percent, percent)
        battery.charging == true -> stringResource(R.string.dish_battery_charging)
        battery.attached == true -> stringResource(R.string.dish_battery_connected)
        else -> null
    }
}

/** Null when the dish does not report USB-C in use; an unread power is not shown as 0 W. */
@Composable
internal fun dishUsbValue(power: DishPowerSource): String? {
    val watts = power.usbC?.powerWatts
    return when {
        watts != null -> stringResource(R.string.dish_watts, watts)
        DishSupply.USB_C in power.supplies || power.usbC?.sourceDetected == true -> stringResource(R.string.dish_usb_connected)
        else -> null
    }
}

internal fun dishPowerOffLabel(reason: DishPowerOff): Int = when (reason) {
    DishPowerOff.MINI2_AUTO_OFF -> R.string.dish_power_off_mini2
    DishPowerOff.BATTERY_AUTO_OFF -> R.string.dish_power_off_battery
    DishPowerOff.BATTERY_LOSS_OF_EXT_POWER_AUTO_OFF -> R.string.dish_power_off_external
    DishPowerOff.BATTERY_NO_BURST_AUTO_OFF -> R.string.dish_power_off_idle
    DishPowerOff.BUTTON_POWER_OFF, DishPowerOff.MCU_BUTTON_POWER_OFF -> R.string.dish_power_off_button
}

/** Friendly family name, or null when the reported revision is not one this app can name. */
@Composable
internal fun dishModelLabel(hardwareVersion: String): String? = when (DishModel.fromHardware(hardwareVersion)) {
    DishModel.REV4 -> stringResource(R.string.dish_model_rev4)
    DishModel.MINI -> stringResource(R.string.dish_model_mini)
    DishModel.MINI_2 -> stringResource(R.string.dish_model_mini2)
    DishModel.UNKNOWN -> null
}

@Composable
private fun dishMinutes(minutes: Long): String =
    if (minutes < 60L) stringResource(R.string.dish_minutes, minutes)
    else stringResource(R.string.ui_duration_hours_minutes, minutes / 60L, minutes % 60L)

/** [thermalEvents] are the dated battery alerts already stored in the history. */
@Composable
internal fun DishPowerCard(snapshot: DishySnapshot, thermalEvents: List<HistoryEntry> = emptyList()) {
    val power = snapshot.livePowerSource() ?: return
    DishTelemetryCard(R.string.dish_supply_title) {
        val supplies = buildList {
            if (DishSupply.USB_C in power.supplies) add(stringResource(R.string.dish_supply_usbc))
            if (DishSupply.BATTERY in power.supplies) add(stringResource(R.string.dish_supply_battery))
            if (power.hasUnknownSupply) add(stringResource(R.string.dish_supply_unknown))
        }
        if (supplies.isNotEmpty()) Text(supplies.joinToString(", "))
        power.battery?.let { battery ->
            battery.stateOfChargePercent?.let { percent ->
                InfoRow(stringResource(R.string.dish_battery_level), stringResource(R.string.dish_battery_charge_percent, percent))
                // The row above already says the value.
                LinearProgressIndicator(progress = { percent / 100f },
                    modifier = Modifier.fillMaxWidth().height(8.dp).clearAndSetSemantics {})
            }
            battery.attached?.let { DishFlag(R.string.dish_battery_attached, it) }
            battery.charging?.let { DishFlag(R.string.dish_battery_charging, it) }
            battery.minutesToCharge?.let { InfoRow(stringResource(R.string.dish_battery_to_charge), dishMinutes(it)) }
            battery.minutesToEmpty?.let { InfoRow(stringResource(R.string.dish_battery_to_empty), dishMinutes(it)) }
            battery.powerWatts?.let { InfoRow(stringResource(R.string.dish_battery_power), stringResource(R.string.dish_watts, it)) }
            battery.temperatureC?.let { InfoRow(stringResource(R.string.dish_battery_temp), stringResource(R.string.dish_celsius, it)) }
        }
        power.usbC?.let { usb ->
            usb.powerWatts?.let { InfoRow(stringResource(R.string.dish_usb_power), stringResource(R.string.dish_watts, it)) }
            usb.maxPowerWatts?.let { InfoRow(stringResource(R.string.dish_usb_max), stringResource(R.string.dish_watts, it)) }
            usb.sourceDetected?.let { DishFlag(R.string.dish_usb_source, it) }
            usb.sinkDetected?.let { DishFlag(R.string.dish_usb_sink, it) }
        }
        power.rfIdlePowerOffActive?.let { DishFlag(R.string.dish_rf_idle_power_off, it) }
        DishAutoOff(R.string.dish_auto_off_external, power.externalPowerAutoOff, power.externalPowerTimeoutSeconds)
        DishAutoOff(R.string.dish_auto_off_idle, power.noBurstAutoOff, power.noBurstTimeoutSeconds)
        DishPowerOff.fromWire(snapshot.rebootReason)?.let {
            InfoRow(stringResource(R.string.dish_power_off_last), stringResource(dishPowerOffLabel(it)))
        }
        if (thermalEvents.isNotEmpty()) {
            Text(stringResource(R.string.dish_battery_alerts), Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleSmall)
            thermalEvents.take(3).forEach {
                InfoRow(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it.timestamp)),
                    telemetryLabel(HistoryEventCodec.parse(it.label).payload))
            }
        }
    }
}

/** Scheduled saving exists on every dish; the card appears only when the dish says it is enabled. */
@Composable
internal fun DishPowerSaveCard(snapshot: DishySnapshot) {
    val save = snapshot.powerSave.takeIf { snapshot.isOnline && !snapshot.isFromCache && it?.enabled == true } ?: return
    DishTelemetryCard(R.string.dish_power_save_title) {
        Text(stringResource(R.string.dish_power_save_on))
        save.durationMinutes?.let { InfoRow(stringResource(R.string.dish_power_save_duration), dishMinutes(it)) }
    }
}

@Composable
private fun DishAutoOff(label: Int, enabled: Boolean?, timeoutSeconds: Long?) {
    if (enabled == null) return
    if (enabled && timeoutSeconds != null && timeoutSeconds > 0L) InfoRow(stringResource(label),
        stringResource(R.string.dish_auto_off_on_after,
            if (timeoutSeconds < 60L) stringResource(R.string.ui_duration_seconds_short, timeoutSeconds)
            else dishMinutes(timeoutSeconds / 60L)))
    else DishFlag(label, enabled)
}

@Composable
internal fun DishConsumptionReport(report: DishTelemetryReport, showEnergy: Boolean = true) {
    if (report.consumption.isEmpty()) return
    Text(stringResource(R.string.dish_consumption), Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleMedium)
    if (showEnergy) report.consumptionWh?.let {
        Text(stringResource(R.string.dish_consumption_observed, it, report.consumptionSeconds))
    }
    ReportChart(report.consumption, stringResource(R.string.dish_consumption), unit = "W")
}

@Composable
private fun DishFlag(label: Int, value: Boolean) {
    InfoRow(stringResource(label), stringResource(if (value) R.string.dish_flag_yes else R.string.dish_flag_no))
}

@Composable
private fun DishTelemetryCard(title: Int, content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = DashDesign.section,
        color = amoledCardColor(MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(title), Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

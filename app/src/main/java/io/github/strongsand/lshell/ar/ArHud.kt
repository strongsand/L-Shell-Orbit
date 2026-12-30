package io.github.strongsand.lshell.ar

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.strongsand.lshell.DashDesign
import io.github.strongsand.lshell.DashFeedback
import io.github.strongsand.lshell.LocalOrbitMotion
import io.github.strongsand.lshell.OrbitActionButton
import io.github.strongsand.lshell.OrbitActionStyle
import io.github.strongsand.lshell.OrbitFilterChip
import io.github.strongsand.lshell.OrbitMotion
import io.github.strongsand.lshell.OrbitMotionRole
import io.github.strongsand.lshell.OrbitSymbols
import io.github.strongsand.lshell.R
import io.github.strongsand.lshell.hapticClick
import io.github.strongsand.lshell.pressMotion

@Composable
internal fun arColorScheme(): ColorScheme = MaterialTheme.colorScheme

@Composable
internal fun ArIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    feedback: DashFeedback = DashFeedback.TAP,
    emphasized: Boolean = false
) {
    val interaction = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = hapticClick(feedback, onClick),
        modifier = modifier.size(48.dp).pressMotion(interaction),
        interactionSource = interaction,
        shape = if (emphasized) DashDesign.cookie else DashDesign.pill,
        color = if (emphasized) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = if (emphasized) colors.onPrimaryContainer else colors.onSurface
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(23.dp))
        }
    }
}

@Composable
internal fun ArHud(
    angles: () -> Pair<Int, Int>?, satelliteStatus: String, gpsStatus: String, sensor: String,
    gpsQuality: ArGpsQuality, hasCompass: Boolean, hasPreciseLocation: Boolean,
    catalogLoading: Boolean, catalogDiagnostic: String?,
    overlayEnabled: Boolean, overlayStatus: String, onToggleOverlay: () -> Unit,
    onlyDishView: Boolean, dishOrientationAvailable: Boolean, onToggleDishView: () -> Unit,
    generationFilter: SatelliteGeneration?, onGenerationSelected: (SatelliteGeneration?) -> Unit,
    maxDistanceKm: Int, onDistanceSelected: (Int) -> Unit,
    phase: FaseCalibracao, bottomInset: Dp, onExit: () -> Unit, onHide: () -> Unit,
    onRefresh: () -> Unit, onCalibrate: () -> Unit, onCancelCalibration: () -> Unit,
    visualControls: @Composable () -> Unit,
    issue: @Composable () -> Unit,
    onInspectFocused: (() -> Unit)?, inspectFocusedLabel: String?
) {
    var controlsOpen by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().statusBarsPadding().padding(bottom = bottomInset)
        .padding(horizontal = 12.dp, vertical = 8.dp)) {
        Column(
            Modifier.widthIn(max = 480.dp).fillMaxWidth().align(Alignment.TopCenter),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(shape = DashDesign.hero, color = colors.surfaceContainer) {
                Row(
                    Modifier.fillMaxWidth().padding(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ArIconButton(OrbitSymbols.ArrowBack, stringResource(R.string.editorial_exit_ar), onExit)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.editorial_sky), Modifier.semantics { heading() },
                            style = MaterialTheme.typography.titleLarge)
                        Text(satelliteStatus, color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium)
                    }
                    ArIconButton(OrbitSymbols.Fullscreen, stringResource(R.string.editorial_hide_ar),
                        onHide, feedback = DashFeedback.TOGGLE_OFF, emphasized = true)
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                ArGpsQualityChip(gpsQuality, onClick = { controlsOpen = true }, modifier = Modifier.weight(1f, fill = false))
                ArIconButton(OrbitSymbols.Tune, stringResource(R.string.ar_controls), { controlsOpen = true })
            }
            issue()
        }
        if (phase != FaseCalibracao.Desativada && !controlsOpen) {
            OrbitActionButton(hapticClick { controlsOpen = true },
                modifier = Modifier.align(Alignment.BottomCenter).widthIn(max = 480.dp),
                style = OrbitActionStyle.SECONDARY) {
                Icon(OrbitSymbols.MyLocation, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.editorial_gps_heading))
            }
        } else if (onInspectFocused != null && inspectFocusedLabel != null) {
            OrbitActionButton(hapticClick(action = onInspectFocused),
                modifier = Modifier.align(Alignment.BottomCenter).widthIn(max = 480.dp),
                style = OrbitActionStyle.SECONDARY) {
                Icon(OrbitSymbols.SatelliteAlt, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(inspectFocusedLabel)
            }
        }
    }

    if (controlsOpen) {
        ModalBottomSheet(
            onDismissRequest = { controlsOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = DashDesign.hero,
            containerColor = colors.surfaceContainer,
            tonalElevation = 0.dp
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.ar_controls), Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall)
                    ArIconButton(OrbitSymbols.Close, stringResource(R.string.ar_close_controls), { controlsOpen = false })
                }
                ArControlSection(stringResource(R.string.ar_view_options), OrbitSymbols.Visibility) {
                    visualControls()
                    ArSkyFilters(
                        overlayEnabled, overlayStatus, onToggleOverlay,
                        onlyDishView, dishOrientationAvailable, onToggleDishView,
                        generationFilter, onGenerationSelected, maxDistanceKm, onDistanceSelected
                    )
                }
                ArControlSection(stringResource(R.string.editorial_estimated_positions), OrbitSymbols.Explore) {
                    angles()?.let { (azimuth, elevation) ->
                        Text(stringResource(R.string.ar_link_angles, azimuth, elevation),
                            style = MaterialTheme.typography.titleMedium)
                    }
                    Text(gpsStatus, style = MaterialTheme.typography.bodyMedium)
                    Text(sensor, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    HorizontalDivider()
                    Text(satelliteStatus, style = MaterialTheme.typography.bodyMedium)
                    catalogDiagnostic?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    OrbitActionButton(hapticClick(action = onRefresh), enabled = !catalogLoading,
                        style = OrbitActionStyle.COMMAND) {
                        Icon(OrbitSymbols.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.editorial_refresh_catalog))
                    }
                }
                if (!hasCompass && hasPreciseLocation) CalibrationPanel(phase, onCalibrate, onCancelCalibration)
            }
        }
    }
}

@Composable
private fun ArControlSection(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = DashDesign.section, color = colors.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, null, tint = colors.primary, modifier = Modifier.size(20.dp))
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            }
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArSkyFilters(
    overlayEnabled: Boolean, overlayStatus: String, onToggleOverlay: () -> Unit,
    onlyDishView: Boolean, dishOrientationAvailable: Boolean, onToggleDishView: () -> Unit,
    generationFilter: SatelliteGeneration?, onGenerationSelected: (SatelliteGeneration?) -> Unit,
    maxDistanceKm: Int, onDistanceSelected: (Int) -> Unit
) {
    var generationOpen by remember { mutableStateOf(false) }
    var distanceOpen by remember { mutableStateOf(false) }
    val notesColor = MaterialTheme.colorScheme.onSurfaceVariant
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OrbitFilterChip(overlayEnabled, hapticClick(action = onToggleOverlay),
            label = { Text(stringResource(R.string.overlay_title)) },
            leadingIcon = { Icon(OrbitSymbols.Layers, null, Modifier.size(18.dp)) })
        OrbitFilterChip(onlyDishView, hapticClick(action = onToggleDishView), enabled = dishOrientationAvailable,
            label = { Text(stringResource(R.string.editorial_estimated_fov)) },
            leadingIcon = { Icon(OrbitSymbols.Visibility, null, Modifier.size(18.dp)) })
        Box {
            AssistChip(onClick = hapticClick { generationOpen = true }, shape = DashDesign.pill,
                modifier = Modifier.heightIn(min = 48.dp),
                label = { Text(generationFilter?.let { generationLabel(it) } ?: stringResource(R.string.satellite_generation_all)) },
                leadingIcon = { Icon(OrbitSymbols.SatelliteAlt, null, Modifier.size(18.dp)) },
                trailingIcon = { Icon(OrbitSymbols.ArrowDropDown, null, Modifier.size(18.dp)) })
            DropdownMenu(expanded = generationOpen, onDismissRequest = { generationOpen = false }) {
                (listOf<SatelliteGeneration?>(null) + SatelliteGeneration.entries).forEach { generation ->
                    DropdownMenuItem(
                        text = { Text(generation?.let { generationLabel(it) } ?: stringResource(R.string.satellite_generation_all)) },
                        leadingIcon = { Icon(OrbitSymbols.SatelliteAlt, null, Modifier.size(20.dp),
                            tint = generation?.visualColor(MaterialTheme.colorScheme) ?: notesColor) },
                        trailingIcon = if (generation == generationFilter) { { Icon(OrbitSymbols.Check, null) } } else null,
                        onClick = hapticClick {
                            onGenerationSelected(generation)
                            generationOpen = false
                        }
                    )
                }
                Text(stringResource(R.string.satellite_generation_note), style = MaterialTheme.typography.bodySmall,
                    color = notesColor, modifier = Modifier.widthIn(max = 260.dp).padding(12.dp))
            }
        }
        Box {
            AssistChip(onClick = hapticClick { distanceOpen = true }, shape = DashDesign.pill,
                modifier = Modifier.heightIn(min = 48.dp),
                label = { Text(arDistanceLabel(maxDistanceKm)) },
                leadingIcon = { Icon(OrbitSymbols.Tune, null, Modifier.size(18.dp)) },
                trailingIcon = { Icon(OrbitSymbols.ArrowDropDown, null, Modifier.size(18.dp)) })
            DropdownMenu(expanded = distanceOpen, onDismissRequest = { distanceOpen = false }) {
                Text(stringResource(R.string.editorial_satellite_distance), style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                listOf(500, 750, 1_000, 1_500, 2_000, 0).forEach { distance ->
                    DropdownMenuItem(
                        text = { Text(arDistanceLabel(distance)) },
                        trailingIcon = if (distance == maxDistanceKm) { { Icon(OrbitSymbols.Check, null) } } else null,
                        onClick = hapticClick {
                            onDistanceSelected(distance)
                            distanceOpen = false
                        }
                    )
                }
                Text(stringResource(R.string.editorial_distance_filter_note), style = MaterialTheme.typography.bodySmall,
                    color = notesColor, modifier = Modifier.widthIn(max = 260.dp).padding(12.dp))
            }
        }
    }
    if (overlayEnabled) Text(overlayStatus, style = MaterialTheme.typography.bodySmall, color = notesColor)
    if (onlyDishView || !dishOrientationAvailable) {
        Text(stringResource(if (onlyDishView) R.string.editorial_estimated_fov_note else R.string.editorial_orientation_filter_note),
            style = MaterialTheme.typography.bodySmall, color = notesColor)
    }
}

@Composable
private fun arDistanceLabel(distance: Int): String =
    if (distance == 0) stringResource(R.string.editorial_no_distance_limit)
    else stringResource(R.string.editorial_max_distance, distance)

@Composable
internal fun ArIssueCard(title: String, message: String?, actionLabel: String, onAction: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = DashDesign.section, color = colors.tertiaryContainer, contentColor = colors.onTertiaryContainer) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            TextButton(onClick = hapticClick(action = onAction),
                modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onTertiaryContainer)) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
private fun CalibrationPanel(phase: FaseCalibracao, onStart: () -> Unit, onCancel: () -> Unit) {
    ArControlSection(stringResource(R.string.editorial_gps_heading), OrbitSymbols.MyLocation) {
        when (phase) {
            FaseCalibracao.Desativada -> {
                Text(stringResource(R.string.editorial_gps_heading_help), style = MaterialTheme.typography.bodySmall)
                OrbitActionButton(hapticClick(DashFeedback.SPECIAL, onStart), style = OrbitActionStyle.SECONDARY) {
                    Text(stringResource(R.string.editorial_calibrate_heading))
                }
            }
            FaseCalibracao.AguardandoGps -> {
                Text(stringResource(R.string.editorial_gps_heading_wait), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (LocalOrbitMotion.current) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is FaseCalibracao.Caminhando -> {
                Text(stringResource(R.string.editorial_gps_walk), style = MaterialTheme.typography.bodySmall)
                val progress by animateFloatAsState((phase.distanciaMetros / 20f).coerceIn(0f, 1f),
                    OrbitMotion.spec(OrbitMotionRole.STATE, LocalOrbitMotion.current), label = "calibration distance")
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(8.dp))
                Text(stringResource(R.string.ar_calibration_distance, phase.distanciaMetros),
                    style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            }
            is FaseCalibracao.Concluida -> Text(stringResource(R.string.editorial_heading_ready, phase.azimute.toInt()),
                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (phase is FaseCalibracao.AguardandoGps || phase is FaseCalibracao.Caminhando) {
            OrbitActionButton(hapticClick(action = onCancel), style = OrbitActionStyle.COMMAND) {
                Text(stringResource(R.string.editorial_cancel))
            }
        }
    }
}

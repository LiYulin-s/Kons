package uk.yurin.kons.shell.launcher

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import uk.yurin.kons.launcher.LauncherSpec
import uk.yurin.kons.launcher.launcher
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_grid_view
import uk.yurin.kons.resources.ic_view_list
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon

internal enum class LauncherKind(val label: String) {
    Grid("Grid"),
    List("List");

    val icon
        get() = when (this) {
            Grid -> Res.drawable.ic_grid_view
            List -> Res.drawable.ic_view_list
        }
}

/** Launcher presets by name; an unknown preset in a future/legacy file falls back to [LauncherKind.Grid]. */
internal object LauncherKindSerializer : KSerializer<LauncherKind> {
    override val descriptor = PrimitiveSerialDescriptor("LauncherKind", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: LauncherKind) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): LauncherKind {
        val name = decoder.decodeString()
        return LauncherKind.entries.firstOrNull { it.name == name } ?: LauncherKind.Grid
    }
}

/** Built-in launcher behaviour: selected presentation kind, pinned strip visibility and grid density. */
@Immutable
@Serializable
internal data class LauncherState(
    val showPinned: Boolean = true,
    val gridMinCellWidthDp: Int = DefaultGridCellWidthDp,
    @Serializable(with = LauncherKindSerializer::class) val kind: LauncherKind = LauncherKind.Grid,
) {
    fun normalized(): LauncherState {
        val clamped = gridMinCellWidthDp.coerceIn(MinGridCellWidthDp, MaxGridCellWidthDp)
        return if (clamped == gridMinCellWidthDp) this else copy(gridMinCellWidthDp = clamped)
    }

    companion object {
        const val MinGridCellWidthDp = 80
        const val MaxGridCellWidthDp = 160
        const val DefaultGridCellWidthDp = 104
    }
}

/**
 * Pure launcher content defined via the [launcher] DSL: renders the built-in
 * [AppBrowser] over the [uk.yurin.kons.scope.ShellScope]-supplied application
 * lists and reports the chosen [uk.yurin.kons.apps.DesktopApp] or dismissal.
 */
internal val Launcher: LauncherSpec<LauncherState> = launcher(
    id = "default",
    label = "Launcher",
    serializer = LauncherState.serializer(),
    defaultPreferences = { LauncherState() },
) {
    normalize { it.normalized() }

    content { state, ctx, modifier ->
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = modifier.fillMaxSize().onKeyEvent { event ->
                if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                    ctx.onDismiss()
                    true
                } else {
                    false
                }
            },
        ) {
            AppBrowser(
                apps = applications.installed,
                pinnedApps = applications.pinned,
                iconLoader = applications.iconLoader,
                state = state,
                searchFocusRequester = ctx.searchFocusRequester,
                onSelect = ctx.onSelect,
                onDismiss = ctx.onDismiss,
                dragHandle = ctx.dragHandle,
                actions = ctx.actions,
                onPinned = if (applications.canEditPins) applications::pin else null,
                onUnpinned = if (applications.canEditPins) applications::unpin else null,
                onMovePinned = if (applications.canEditPins) applications::movePinned else null,
                modifier = Modifier.fillMaxSize().padding(16.dp),
            )
        }
    }

    configurator { state, onSet, modifier ->
        val current = state.normalized()
        Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle("Launcher style")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                LauncherKind.entries.forEachIndexed { index, kind ->
                    SegmentedButton(
                        selected = current.kind == kind,
                        onClick = { onSet(current.copy(kind = kind)) },
                        shape = SegmentedButtonDefaults.itemShape(index, LauncherKind.entries.size),
                        icon = {
                            ShellIcon(
                                kind.icon,
                                contentDescription = null,
                                modifier = Modifier.size(SegmentedButtonDefaults.IconSize),
                            )
                        },
                    ) {
                        Text(kind.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            SettingSwitch("Show pinned apps", current.showPinned) { show ->
                onSet(current.copy(showPinned = show))
            }
            AnimatedVisibility(
                visible = current.kind == LauncherKind.Grid,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SectionTitle("Grid density")
                        val densityLabel = when {
                            current.gridMinCellWidthDp <= 96 -> "Compact"
                            current.gridMinCellWidthDp >= 128 -> "Comfortable"
                            else -> "Standard"
                        }
                        Text(
                            densityLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Slider(
                        value = current.gridMinCellWidthDp.toFloat(),
                        onValueChange = { width ->
                            onSet(
                                current.copy(
                                    gridMinCellWidthDp = width.roundToInt()
                                        .coerceIn(LauncherState.MinGridCellWidthDp, LauncherState.MaxGridCellWidthDp),
                                ),
                            )
                        },
                        valueRange = LauncherState.MinGridCellWidthDp.toFloat()..LauncherState.MaxGridCellWidthDp.toFloat(),
                        modifier = Modifier.semantics { contentDescription = "Grid cell width" },
                    )
                }
            }
        }
    }
}

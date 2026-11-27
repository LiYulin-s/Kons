// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.ime.resources.Res
import uk.yurin.kons.ime.resources.ic_check
import uk.yurin.kons.ime.resources.ic_keyboard
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodInfo

/**
 * Non-focusing engine selector popup. Lists every enabled engine from the real
 * inventory, marks the current engine, and surfaces engine availability errors.
 */
@Composable
fun InputMethodSelector(controller: ImeUiController, modifier: Modifier = Modifier) {
    val state by controller.uiState.collectAsState()
    val methods by controller.methods.collectAsState()
    val region = remember { Any() }
    val scroll = rememberScrollState()
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = ImePopupShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
        modifier = modifier
            .imeHitRegion(controller, region)
            .imeBlockPassthrough()
            .imeNoFocus(),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(scroll).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                "Input method",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
            val availability = state.availability
            val error = state.error?.message ?: controller.interactionError
            if (availability == InputMethodAvailability.Unavailable ||
                availability == InputMethodAvailability.Closed
            ) {
                Text(
                    error ?: "Input method engine is not available",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            } else if (error != null) {
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
            if (methods.enabled.isEmpty()) {
                Text(
                    "No input methods are enabled",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
            val byId = methods.available.associateBy(InputMethodInfo::id)
            for (id in methods.enabled) {
                val info = byId[id]
                InputMethodChoice(
                    id = id,
                    name = info?.name ?: id,
                    detail = inputMethodDetail(info?.name, info?.nativeName, info?.label),
                    current = methods.current == id || state.currentInputMethod?.id == id,
                    enabled = availability == InputMethodAvailability.Ready,
                    onSelect = { controller.selectInputMethod(id) },
                )
            }
        }
    }
}

fun inputMethodDetail(name: String?, nativeName: String?, label: String?): String? {
    val native = nativeName.orEmpty()
    return when {
        native.isNotEmpty() && native != name -> native
        !label.isNullOrEmpty() && label != name -> label
        else -> null
    }
}

@Composable
fun InputMethodChoice(
    id: String,
    name: String,
    detail: String?,
    current: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var hovered by remember { mutableStateOf(false) }
    val background = when {
        current -> MaterialTheme.colorScheme.secondaryContainer
        hovered && enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        else -> Color.Transparent
    }
    val rowShape = MaterialTheme.shapes.medium
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(rowShape)
            .background(background, rowShape)
            .testTag(ImeTags.selector(id))
            .imeNoFocus()
            .imeHover { hovered = it }
            .selectable(selected = current, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ImeIcon(
            Res.drawable.ic_keyboard,
            name,
            Modifier.size(18.dp),
            tint = if (current) MaterialTheme.colorScheme.onSecondaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.weight(1f)) {
            Text(
                name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (current) FontWeight.Medium else FontWeight.Normal,
                color = if (current) MaterialTheme.colorScheme.onSecondaryContainer
                else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail != null) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (current) {
                        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.82f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (current) {
            ImeIcon(
                Res.drawable.ic_check,
                "Current input method",
                Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

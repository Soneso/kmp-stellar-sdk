package com.soneso.smartdemo.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// The web build of Compose Multiplatform 1.9.3 exposes every clickable node as a button and
// passes no checked or selected state to the browser's accessibility tree. The controls below
// therefore carry their state in their accessible name, so a screen reader announces it on
// every platform.

/** The accessible name of an option: its [label] and whether it is selected. */
fun selectionName(label: String, selected: Boolean): String =
    if (selected) "$label, selected" else "$label, not selected"

/** The accessible name of a check box: its [label] and whether it is checked. */
fun checkName(label: String, checked: Boolean): String =
    if (checked) "$label, checked" else "$label, not checked"

/**
 * One option of an [AnnouncedChoices] group.
 *
 * @property value The value the option stands for.
 * @property text The option's text, also the start of its accessible name.
 * @property description A second line shown under the text, or null.
 * @property enabled Whether the option can be chosen.
 */
data class AnnouncedOption<T>(
    val value: T,
    val text: String,
    val description: String? = null,
    val enabled: Boolean = true
)

/**
 * A labelled group of mutually exclusive [options], each a radio button with its text, of which
 * [selected] is chosen, or none when it is null. The options stack in the screen's layout, so no
 * popup takes the form out of the accessibility tree.
 *
 * @param label Name of the group, shown above the options.
 * @param enabled False disables every option.
 */
@Composable
fun <T> AnnouncedChoices(
    label: String,
    options: List<AnnouncedOption<T>>,
    selected: T?,
    enabled: Boolean,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = label, style = MaterialTheme.typography.labelMedium)
        Column(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            options.forEach { option ->
                AnnouncedOptionItem(
                    option = option,
                    isSelected = option.value == selected,
                    enabled = enabled && option.enabled,
                    onSelect = { onSelect(option.value) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun <T> AnnouncedOptionItem(
    option: AnnouncedOption<T>,
    isSelected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        modifier = modifier
            .selectable(selected = isSelected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .semantics { contentDescription = selectionName(option.text, isSelected) }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(selected = isSelected, onClick = null, enabled = enabled)
            Column {
                Text(text = option.text, style = MaterialTheme.typography.bodyMedium)
                option.description?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** A check box with its [label] as one control whose accessible name carries its state. */
@Composable
fun AnnouncedCheckboxRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange)
            .semantics { contentDescription = checkName(label, checked) },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
    }
}

package com.habib.storage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.weight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Compact, lossless message presentation. Expanding never acknowledges or dismisses a notice. */
@Composable
internal fun CompactExpandableMessage(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = 2,
    fontSize: TextUnit = 12.sp,
    onDismiss: (() -> Unit)? = null
) {
    var expanded by remember(text) { mutableStateOf(false) }
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            color = color,
            fontSize = fontSize,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis
        )
        TextButton(onClick = { expanded = true }) { Text("Expand") }
        if (onDismiss != null) {
            TextButton(onClick = onDismiss) { Text("Dismiss") }
        }
    }
    if (expanded) {
        AlertDialog(
            onDismissRequest = { expanded = false },
            title = { Text("Full message") },
            text = { Text(text, color = MaterialTheme.colorScheme.onSurface) },
            confirmButton = {
                TextButton(onClick = { expanded = false }) { Text("Close") }
            }
        )
    }
}

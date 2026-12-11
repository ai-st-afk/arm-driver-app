package ru.profstroyservices.armdriver.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.profstroyservices.armdriver.ui.theme.statusPendingColor
import ru.profstroyservices.armdriver.ui.theme.statusPendingContainer

@Composable
fun DriverTripComment(comment: String?) {
    if (comment.isNullOrBlank()) return

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = statusPendingContainer(),
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, statusPendingColor())
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Комментарий водителю", style = MaterialTheme.typography.labelLarge)
            Text(comment, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        }
    }
}

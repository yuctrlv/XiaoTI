package com.xiaoti.auto.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text

@Composable
fun SectionTitle(text: String, hint: String = "") {
    val c = LspTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = text, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = c.onSurface)
        if (hint.isNotBlank()) Text(text = hint, fontSize = 11.sp, color = c.onSurfaceVariant)
    }
}

@Composable
fun InfoRow(label: String, value: String, color: Color = Color.Unspecified) {
    val c = LspTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, fontSize = 12.sp, color = c.onSurfaceVariant)
        Text(
            text = value,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = if (color == Color.Unspecified) c.onSurface else color,
        )
    }
}

@Composable
fun SettingRow(
    title: String,
    subtitle: String = "",
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val c = LspTheme.colors
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.onSurface)
            if (subtitle.isNotBlank()) Text(text = subtitle, fontSize = 11.sp, color = c.onSurfaceVariant)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = c.onPrimary,
                checkedTrackColor = c.primary,
                uncheckedThumbColor = c.onSurfaceVariant,
                uncheckedTrackColor = c.surfaceSubtle,
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

@Composable
fun BoxScope.TapDot(offset: Offset) {
    Canvas(modifier = Modifier.matchParentSize()) {
        drawCircle(color = Color(0xFFF43F5E), radius = 18f, center = offset, style = Stroke(width = 3f))
        drawCircle(color = Color(0x66F43F5E), radius = 8f, center = offset)
    }
}

fun pct(v: Float): String = "${(v * 100).toInt()}%"

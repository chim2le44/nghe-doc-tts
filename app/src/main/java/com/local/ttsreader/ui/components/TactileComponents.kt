package com.local.ttsreader.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.local.ttsreader.data.db.SourceType
import com.local.ttsreader.data.prefs.PauseDurations
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun TactileCard(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    shape: Shape = RoundedCornerShape(18.dp),
    elevation: Dp = if (highlighted) 7.dp else 3.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val containerColor = if (highlighted) colors.primaryContainer else colors.surface
    val contentColor = if (highlighted) colors.onPrimaryContainer else colors.onSurface
    val borderColor = if (highlighted) {
        colors.primary.copy(alpha = 0.45f)
    } else {
        colors.outlineVariant
    }

    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier,
            shape = shape,
            color = containerColor,
            contentColor = contentColor,
            shadowElevation = elevation,
            tonalElevation = if (highlighted) 2.dp else 0.dp,
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(content = content)
        }
    } else {
        Surface(
            modifier = modifier,
            shape = shape,
            color = containerColor,
            contentColor = contentColor,
            shadowElevation = elevation,
            tonalElevation = if (highlighted) 2.dp else 0.dp,
            border = BorderStroke(1.dp, borderColor)
        ) {
            Column(content = content)
        }
    }
}

@Composable
fun TactilePillSurface(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val containerColor = if (highlighted) colors.primaryContainer else colors.surface
    val contentColor = if (highlighted) colors.onPrimaryContainer else colors.onSurface
    val borderColor = if (highlighted) colors.primary.copy(alpha = 0.4f) else colors.outlineVariant

    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier,
            shape = RoundedCornerShape(24.dp),
            color = containerColor,
            contentColor = contentColor,
            shadowElevation = 2.dp,
            border = BorderStroke(1.dp, borderColor),
            content = content
        )
    } else {
        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(24.dp),
            color = containerColor,
            contentColor = contentColor,
            shadowElevation = 2.dp,
            border = BorderStroke(1.dp, borderColor),
            content = content
        )
    }
}

@Composable
fun SourceTypeBadge(
    sourceType: SourceType,
    modifier: Modifier = Modifier
) {
    val dark = isSystemInDarkTheme()
    val (label, bg, fg) = when (sourceType) {
        SourceType.EPUB -> Triple(
            "EPUB",
            if (dark) Color(0xFF283554) else Color(0xFFE3EBF9),
            if (dark) Color(0xFFAEC8FF) else Color(0xFF20457A)
        )
        SourceType.PDF -> Triple(
            "PDF",
            if (dark) Color(0xFF4A2528) else Color(0xFFFBE4E2),
            if (dark) Color(0xFFF7B1AB) else Color(0xFF9C2B23)
        )
        SourceType.TXT -> Triple(
            "TXT",
            if (dark) Color(0xFF1F3D34) else Color(0xFFDCF2EA),
            if (dark) Color(0xFF91D9C1) else Color(0xFF185B46)
        )
        SourceType.WEB -> Triple(
            "Web",
            if (dark) Color(0xFF233B46) else Color(0xFFDDF0F7),
            if (dark) Color(0xFF95D4EA) else Color(0xFF16566E)
        )
        SourceType.PASTE -> Triple(
            "Text",
            if (dark) Color(0xFF333146) else Color(0xFFEBE8F7),
            if (dark) Color(0xFFC8BFFA) else Color(0xFF4A3D82)
        )
        SourceType.PROCESS_TEXT -> Triple(
            "Đọc ngay",
            if (dark) Color(0xFF453621) else Color(0xFFFAEDD7),
            if (dark) Color(0xFFF2CA8B) else Color(0xFF7B4E10)
        )
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = label,
            color = fg,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            fontSize = 11.sp
        )
    }
}

@Composable
fun TactileProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    fillColor: Color = MaterialTheme.colorScheme.primary
) {
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(CircleShape)
            .background(trackColor)
    ) {
        if (clamped > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(fillColor)
            )
        }
    }
}

@Composable
fun SectionLabel(
    text: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PauseDurationControls(
    pauses: PauseDurations,
    onCommit: (PauseDurations) -> Unit,
    modifier: Modifier = Modifier
) {
    var minorMs by remember(pauses.minorMs) { mutableIntStateOf(pauses.minorMs) }
    var sentenceMs by remember(pauses.sentenceMs) { mutableIntStateOf(pauses.sentenceMs) }
    var paragraphMs by remember(pauses.paragraphMs) { mutableIntStateOf(pauses.paragraphMs) }

    val presets = listOf(
        "Gọn" to PauseDurations.COMPACT,
        "Mặc định" to PauseDurations.DEFAULT,
        "Thư giãn" to PauseDurations.RELAXED
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            presets.forEach { (label, preset) ->
                FilterChip(
                    selected = pauses == preset,
                    onClick = {
                        minorMs = preset.minorMs
                        sentenceMs = preset.sentenceMs
                        paragraphMs = preset.paragraphMs
                        onCommit(preset)
                    },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                    )
                )
            }
        }

        PauseSliderRow(
            label = "Dấu phẩy / vế câu",
            ms = minorMs,
            maxMs = 1_000,
            onValueChange = { minorMs = it },
            onFinished = {
                onCommit(PauseDurations(minorMs, sentenceMs, paragraphMs))
            }
        )
        PauseSliderRow(
            label = "Giữa các câu (. ! ?)",
            ms = sentenceMs,
            maxMs = 1_500,
            onValueChange = { sentenceMs = it },
            onFinished = {
                onCommit(PauseDurations(minorMs, sentenceMs, paragraphMs))
            }
        )
        PauseSliderRow(
            label = "Xuống đoạn",
            ms = paragraphMs,
            maxMs = 2_000,
            onValueChange = { paragraphMs = it },
            onFinished = {
                onCommit(PauseDurations(minorMs, sentenceMs, paragraphMs))
            }
        )
    }
}

@Composable
private fun PauseSliderRow(
    label: String,
    ms: Int,
    maxMs: Int,
    onValueChange: (Int) -> Unit,
    onFinished: () -> Unit
) {
    Column {
        Text(
            text = "$label: ${formatPauseSeconds(ms)}",
            style = MaterialTheme.typography.bodyMedium
        )
        Slider(
            value = ms.toFloat(),
            onValueChange = { raw ->
                val snapped = ((raw / 50f).roundToInt() * 50).coerceIn(0, maxMs)
                onValueChange(snapped)
            },
            valueRange = 0f..maxMs.toFloat(),
            onValueChangeFinished = onFinished
        )
    }
}

private fun formatPauseSeconds(ms: Int): String =
    String.format(Locale.US, "%.2fs", ms / 1000f)

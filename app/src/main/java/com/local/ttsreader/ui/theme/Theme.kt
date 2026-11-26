package com.local.ttsreader.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val LightColors = lightColorScheme(
    primary = Color(0xFF2B4C7E),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE7F7),
    onPrimaryContainer = Color(0xFF102442),
    secondary = Color(0xFF56657A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE3EAF4),
    onSecondaryContainer = Color(0xFF1B2838),
    tertiary = Color(0xFF3E6B5C),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD6EDE4),
    onTertiaryContainer = Color(0xFF0E2B22),
    background = Color(0xFFF2EFE9),
    onBackground = Color(0xFF1A1D23),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1A1D23),
    surfaceVariant = Color(0xFFE6E1D7),
    onSurfaceVariant = Color(0xFF5A6270),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F6F1),
    surfaceContainer = Color(0xFFF2EFE9),
    surfaceContainerHigh = Color(0xFFEAE5DC),
    surfaceContainerHighest = Color(0xFFE2DDD3),
    outline = Color(0xFFC5BEB2),
    outlineVariant = Color(0xFFE2DDD4),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AB4F8),
    onPrimary = Color(0xFF0B2242),
    primaryContainer = Color(0xFF1E3554),
    onPrimaryContainer = Color(0xFFDCE7F7),
    secondary = Color(0xFFAAB8CC),
    onSecondary = Color(0xFF182436),
    secondaryContainer = Color(0xFF273345),
    onSecondaryContainer = Color(0xFFD9E3F0),
    tertiary = Color(0xFF81C7B0),
    onTertiary = Color(0xFF0A2A20),
    tertiaryContainer = Color(0xFF1D4035),
    onTertiaryContainer = Color(0xFFD6EDE4),
    background = Color(0xFF0F131A),
    onBackground = Color(0xFFECEFF4),
    surface = Color(0xFF1A212D),
    onSurface = Color(0xFFECEFF4),
    surfaceVariant = Color(0xFF283244),
    onSurfaceVariant = Color(0xFF9BA5B4),
    surfaceContainerLowest = Color(0xFF141A24),
    surfaceContainerLow = Color(0xFF181F2B),
    surfaceContainer = Color(0xFF1E2634),
    surfaceContainerHigh = Color(0xFF253042),
    surfaceContainerHighest = Color(0xFF2D394E),
    outline = Color(0xFF435066),
    outlineVariant = Color(0xFF2C374A),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFF9DEDC)
)

private val TtsTypography = Typography(
    titleLarge = TextStyle(
        fontSize = 21.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold
    ),
    bodyLarge = TextStyle(
        fontSize = 17.sp,
        lineHeight = 27.sp,
        fontWeight = FontWeight.Normal
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium
    )
)

private val TtsShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun TtsReaderTheme(
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val darkTheme = isSystemInDarkTheme()
    val colorScheme = if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val context = LocalContext.current
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (darkTheme) DarkColors else LightColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = TtsTypography,
        shapes = TtsShapes,
        content = content
    )
}

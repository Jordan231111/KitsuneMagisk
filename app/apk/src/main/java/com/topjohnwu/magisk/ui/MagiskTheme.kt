package com.topjohnwu.magisk.ui

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.google.android.material.color.utilities.DynamicColor
import com.google.android.material.color.utilities.Hct
import com.google.android.material.color.utilities.MaterialDynamicColors
import com.google.android.material.color.utilities.SchemeTonalSpot
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.model.ColorMode

@SuppressLint("RestrictedApi")
fun dynamicColorScheme(
    seed: Color,
    isDark: Boolean,
    contrastLevel: Double = 0.0
): ColorScheme {
    val scheme = SchemeTonalSpot(Hct.fromInt(seed.toArgb()), isDark, contrastLevel)
    val dyn = MaterialDynamicColors()
    fun DynamicColor.toColor() = Color(getArgb(scheme))

    return ColorScheme(
        primary = dyn.primary().toColor(),
        onPrimary = dyn.onPrimary().toColor(),
        primaryContainer = dyn.primaryContainer().toColor(),
        onPrimaryContainer = dyn.onPrimaryContainer().toColor(),
        inversePrimary = dyn.inversePrimary().toColor(),
        secondary = dyn.secondary().toColor(),
        onSecondary = dyn.onSecondary().toColor(),
        secondaryContainer = dyn.secondaryContainer().toColor(),
        onSecondaryContainer = dyn.onSecondaryContainer().toColor(),
        tertiary = dyn.tertiary().toColor(),
        onTertiary = dyn.onTertiary().toColor(),
        tertiaryContainer = dyn.tertiaryContainer().toColor(),
        onTertiaryContainer = dyn.onTertiaryContainer().toColor(),
        background = dyn.background().toColor(),
        onBackground = dyn.onBackground().toColor(),
        surface = dyn.surface().toColor(),
        onSurface = dyn.onSurface().toColor(),
        surfaceVariant = dyn.surfaceVariant().toColor(),
        onSurfaceVariant = dyn.onSurfaceVariant().toColor(),
        surfaceTint = dyn.surfaceTint().toColor(),
        inverseSurface = dyn.inverseSurface().toColor(),
        inverseOnSurface = dyn.inverseOnSurface().toColor(),
        error = dyn.error().toColor(),
        onError = dyn.onError().toColor(),
        errorContainer = dyn.errorContainer().toColor(),
        onErrorContainer = dyn.onErrorContainer().toColor(),
        outline = dyn.outline().toColor(),
        outlineVariant = dyn.outlineVariant().toColor(),
        scrim = dyn.scrim().toColor(),
        surfaceBright = dyn.surfaceBright().toColor(),
        surfaceDim = dyn.surfaceDim().toColor(),
        surfaceContainer = dyn.surfaceContainer().toColor(),
        surfaceContainerHigh = dyn.surfaceContainerHigh().toColor(),
        surfaceContainerHighest = dyn.surfaceContainerHighest().toColor(),
        surfaceContainerLow = dyn.surfaceContainerLow().toColor(),
        surfaceContainerLowest = dyn.surfaceContainerLowest().toColor(),
        primaryFixed = dyn.primaryFixed().toColor(),
        primaryFixedDim = dyn.primaryFixedDim().toColor(),
        onPrimaryFixed = dyn.onPrimaryFixed().toColor(),
        onPrimaryFixedVariant = dyn.onPrimaryFixedVariant().toColor(),
        secondaryFixed = dyn.secondaryFixed().toColor(),
        secondaryFixedDim = dyn.secondaryFixedDim().toColor(),
        onSecondaryFixed = dyn.onSecondaryFixed().toColor(),
        onSecondaryFixedVariant = dyn.onSecondaryFixedVariant().toColor(),
        tertiaryFixed = dyn.tertiaryFixed().toColor(),
        tertiaryFixedDim = dyn.tertiaryFixedDim().toColor(),
        onTertiaryFixed = dyn.onTertiaryFixed().toColor(),
        onTertiaryFixedVariant = dyn.onTertiaryFixedVariant().toColor(),
    )
}

// The original eight entries use the stored ordinals of the View-based manager.
enum class ManagerPalette(
    val label: String, val lightSeed: Color, val secondarySeed: Color = lightSeed,
    val darkSeed: Color = lightSeed,
) {
    PIPLUP("Piplup", Color(0xFF4EAFF5), Color(0xFF3E78AF)),
    AMOLED("AMOLED", Color(0xFF4EAFF5), Color(0xFF3E78AF)),
    RAYQUAZA("Rayquaza", Color(0xFF68A17F), Color(0xFF2F6D43)),
    ZAPDOS("Zapdos", Color(0xFFF2B90D), Color(0xFFB29667), Color(0xFFFBD179)),
    CHARMELEON("Charmeleon", Color(0xFFDB7366), Color(0xFFB65247)),
    MEW("Mew", Color(0xFFB3566C), Color(0xFFB5889B), Color(0xFFD9ADB7)),
    SALAMENCE("Salamence", Color(0xFF70B2C6), Color(0xFFC06A75)),
    FRAXURE("Fraxure (Legacy)", Color(0xFF009688), Color(0xFFCC0047)),
    NEXT("KitsuneMagisk Next", Color(0xFF00AF9C));

    companion object {
        fun fromPreferences(prefs: SharedPreferences): ManagerPalette {
            val legacyAppearance = prefs.contains(Config.Key.DARK_THEME) && !prefs.contains(Config.Key.COLOR_MODE)
            val default = if (legacyAppearance) PIPLUP else NEXT
            return entries.getOrNull(prefs.getInt(Config.Key.THEME_ORDINAL, default.ordinal)) ?: NEXT
        }
    }

    fun colors(dark: Boolean): ColorScheme {
        val base = dynamicColorScheme(if (dark) darkSeed else lightSeed, dark)
        if (this == NEXT) return base
        val accent = dynamicColorScheme(secondarySeed, dark)
        val black = dark && (this == AMOLED || this == FRAXURE)
        return base.copy(
            secondary = accent.primary,
            onSecondary = accent.onPrimary,
            secondaryContainer = accent.primaryContainer,
            onSecondaryContainer = accent.onPrimaryContainer,
            background = if (black) Color.Black else base.background,
            surface = if (black) Color.Black else base.surface,
            surfaceDim = if (black) Color.Black else base.surfaceDim,
            surfaceContainerLowest = if (black) Color.Black else base.surfaceContainerLowest,
        )
    }
}

internal fun readColorMode(prefs: SharedPreferences): ColorMode {
    if (prefs.contains(Config.Key.COLOR_MODE)) {
        return ColorMode.fromValue(prefs.getInt(Config.Key.COLOR_MODE, ColorMode.MONET_SYSTEM.value))
    }
    if (prefs.contains(Config.Key.THEME_ORDINAL) || prefs.contains(Config.Key.DARK_THEME)) {
        return ColorMode.forAppearance(prefs.getInt(Config.Key.DARK_THEME, -1), monet = false)
    }
    return ColorMode.MONET_SYSTEM
}

object ThemeState {
    var palette by mutableStateOf(ManagerPalette.fromPreferences(Config.prefs))
        private set
    var mode by mutableStateOf(readColorMode(Config.prefs))
        private set

    fun select(mode: ColorMode, palette: ManagerPalette = this.palette) {
        Config.prefs.edit().putInt(Config.Key.COLOR_MODE, mode.value)
            .putInt(Config.Key.THEME_ORDINAL, palette.ordinal).apply()
        this.mode = mode
        this.palette = palette
    }
}

val MagiskShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

val MagiskTypography = Typography(
    headlineLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.25).sp,
    ),
    headlineMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 36.sp,
    ),
    headlineSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 32.sp,
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.15.sp,
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.5.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.25.sp,
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.5.sp,
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.5.sp,
    ),
)

internal val currentPalette: ManagerPalette?
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ThemeState.mode.isMonet) null
        else ThemeState.palette

@Composable
internal fun paletteColors(palette: ManagerPalette?, dark: Boolean): ColorScheme {
    if (palette == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val context = LocalContext.current
        return if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
    return remember(palette, dark) { (palette ?: ManagerPalette.NEXT).colors(dark) }
}

@Composable
fun MagiskTheme(
    content: @Composable () -> Unit
) {
    val mode = ThemeState.mode
    val isDarkTheme = mode.isDark(isSystemInDarkTheme())
    val colorScheme = paletteColors(currentPalette, isDarkTheme)

    val activity = LocalActivity.current
    val view = LocalView.current
    if (!view.isInEditMode && activity != null) {
        SideEffect {
            val window = activity.window
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !isDarkTheme
            controller.isAppearanceLightNavigationBars = !isDarkTheme
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        shapes = MagiskShapes,
        typography = MagiskTypography,
        content = content
    )
}

package com.grayvines.roche.ui.theme

import android.view.WindowInsetsController
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.ThemeMode

/**
 * Core neutral and highlight color tokens from the Roche editorial palette (Verdigris, Timberwolf,
 * Ecru), paired with warm charcoal dark mode and lifted warm paper light mode so accent hues stay
 * sparse while surface layers carry clear tonal depth.
 */
object RochePalette {
    val Verdigris = Color(0xFF48A9A6)
    val Timberwolf = Color(0xFFE4DFDA)
    val Ecru = Color(0xFFD4B483)
}

@Immutable
data class RocheColors(
    val background: Color,
    val surface: Color,
    val surfaceElevated: Color,
    val border: Color,
    val controlOutline: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accentBlue: Color,
    val accentBlueFilled: Color,
    val accentVerdigris: Color,
    val accentEcru: Color,
    val accentIndianRed: Color,
    val tierSGold: Color,
    val isDark: Boolean,
)

internal val DarkRocheColors =
    RocheColors(
        background = Color(0xFF111110),
        surface = Color(0xFF1A1917),
        surfaceElevated = Color(0xFF242320),
        border = Color(0xFF2D2B27),
        controlOutline = Color(0xFF8F8A83),
        textPrimary = Color(0xFFE7E2DC),
        textSecondary = Color(0xFFB0ABA4),
        textMuted = Color(0xFF98938C),
        accentBlue = Color(0xFF66AED4),
        accentBlueFilled = Color(0xFF3A7696),
        accentVerdigris = Color(0xFF54B8B5),
        accentEcru = RochePalette.Ecru,
        accentIndianRed = Color(0xFFE69195),
        tierSGold = Color(0xFFE0B44C),
        isDark = true,
    )

internal val LightRocheColors =
    RocheColors(
        background = Color(0xFFF1EDE7),
        surface = Color(0xFFFAF8F4),
        surfaceElevated = Color(0xFFE7E1D8),
        border = Color(0xFFDAD3C9),
        controlOutline = Color(0xFF6B655E),
        textPrimary = Color(0xFF171E22),
        textSecondary = Color(0xFF40484C),
        textMuted = Color(0xFF52585B),
        accentBlue = Color(0xFF1F5370),
        accentBlueFilled = Color(0xFF2B607E),
        accentVerdigris = Color(0xFF195855),
        accentEcru = Color(0xFF563D14),
        accentIndianRed = Color(0xFF7B262B),
        tierSGold = Color(0xFF614205),
        isDark = false,
    )

private val DarkSurfaceContainerLowest = Color(0xFF0C0C0B)
private val DarkSurfaceContainerLow = Color(0xFF151513)
private val DarkSurfaceContainerHigh = Color(0xFF21201D)
private val LightSurfaceContainerLowest = Color(0xFFFFFFFF)
private val LightSurfaceContainer = Color(0xFFF1EDE7)
private val LightSurfaceContainerHigh = Color(0xFFECE6DE)

val LocalRocheColors = staticCompositionLocalOf { DarkRocheColors }
val LocalHeadlineFont = staticCompositionLocalOf { HeadlineFont.SERIF }
val LocalReaderFontScale = staticCompositionLocalOf { Settings.DEFAULT_READER_FONT_SCALE }

fun HeadlineFont.toFontFamily(): FontFamily =
    if (this == HeadlineFont.SERIF) FontFamily.Serif else FontFamily.SansSerif

@Composable fun currentHeadlineFontFamily(): FontFamily = LocalHeadlineFont.current.toFontFamily()

internal fun resolveRocheColors(themeMode: ThemeMode, systemIsDark: Boolean): RocheColors {
    val isDark =
        when (themeMode) {
            ThemeMode.SYSTEM -> systemIsDark
            ThemeMode.DARK -> true
            ThemeMode.LIGHT -> false
        }
    return if (isDark) DarkRocheColors else LightRocheColors
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private val RocheMotionScheme = MotionScheme.standard()

private val DarkMaterialColorScheme by
    lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildMaterialScheme(DarkRocheColors)
    }
private val LightMaterialColorScheme by
    lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildMaterialScheme(LightRocheColors)
    }
private val SerifTypography by
    lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildTypography(FontFamily.Serif)
    }
private val SansTypography by
    lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildTypography(FontFamily.SansSerif)
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RocheTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    headlineFont: HeadlineFont = HeadlineFont.SERIF,
    readerFontScale: Float = Settings.DEFAULT_READER_FONT_SCALE,
    content: @Composable () -> Unit,
) {
    val systemIsDark = isSystemInDarkTheme()
    val rocheColors = resolveRocheColors(themeMode = themeMode, systemIsDark = systemIsDark)
    val darkTheme = rocheColors.isDark
    val activity = LocalActivity.current
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val appearanceMask =
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val appearance = if (darkTheme) 0 else appearanceMask
            (activity?.window?.insetsController ?: view.windowInsetsController)
                ?.setSystemBarsAppearance(appearance, appearanceMask)
        }
    }

    val colorScheme = if (darkTheme) DarkMaterialColorScheme else LightMaterialColorScheme
    val typography =
        when (headlineFont) {
            HeadlineFont.SERIF -> SerifTypography
            HeadlineFont.SANS -> SansTypography
        }

    CompositionLocalProvider(
        LocalRocheColors provides rocheColors,
        LocalHeadlineFont provides headlineFont,
        LocalReaderFontScale provides readerFontScale,
    ) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = RocheMotionScheme,
            shapes = RocheMaterialShapes,
            typography = typography,
            content = content,
        )
    }
}

object RocheCornerRadius {
    val Micro: Dp = 6.dp
    val Small: Dp = 10.dp
    val Control: Dp = 12.dp
    val Card: Dp = 16.dp
    val Artwork: Dp = 20.dp
    val Sheet: Dp = 28.dp
}

private const val FULL_PILL_PERCENT = 50

object RocheShapes {
    val Pill = RoundedCornerShape(percent = FULL_PILL_PERCENT)
    val Micro = RoundedCornerShape(RocheCornerRadius.Micro)
    val Small = RoundedCornerShape(RocheCornerRadius.Small)
    val Control = RoundedCornerShape(RocheCornerRadius.Control)
    val Card = RoundedCornerShape(RocheCornerRadius.Card)
    val Artwork = RoundedCornerShape(RocheCornerRadius.Artwork)
    val Sheet = RoundedCornerShape(RocheCornerRadius.Sheet)
    val SheetTop =
        RoundedCornerShape(
            topStart = RocheCornerRadius.Sheet,
            topEnd = RocheCornerRadius.Sheet,
        )
    val Dialog = RoundedCornerShape(RocheCornerRadius.Sheet)
}

val RocheMaterialShapes =
    Shapes(
        extraSmall = RocheShapes.Small,
        small = RocheShapes.Control,
        medium = RocheShapes.Card,
        large = RocheShapes.Artwork,
        extraLarge = RocheShapes.Sheet,
    )

internal fun buildMaterialScheme(rocheColors: RocheColors): ColorScheme =
    if (rocheColors.isDark) {
        darkColorScheme(
            primary = rocheColors.accentBlue,
            onPrimary = rocheColors.background,
            secondary = rocheColors.accentVerdigris,
            onSecondary = rocheColors.background,
            tertiary = rocheColors.accentEcru,
            onTertiary = rocheColors.background,
            error = rocheColors.accentIndianRed,
            onError = rocheColors.background,
            background = rocheColors.background,
            onBackground = rocheColors.textPrimary,
            surface = rocheColors.surface,
            onSurface = rocheColors.textPrimary,
            surfaceVariant = rocheColors.surfaceElevated,
            onSurfaceVariant = rocheColors.textSecondary,
            surfaceContainerLowest = DarkSurfaceContainerLowest,
            surfaceContainerLow = DarkSurfaceContainerLow,
            surfaceContainer = rocheColors.surface,
            surfaceContainerHigh = DarkSurfaceContainerHigh,
            surfaceContainerHighest = rocheColors.surfaceElevated,
            outline = rocheColors.controlOutline,
            outlineVariant = rocheColors.border,
        )
    } else {
        lightColorScheme(
            primary = rocheColors.accentBlue,
            onPrimary = Color.White,
            secondary = rocheColors.accentVerdigris,
            onSecondary = Color.White,
            tertiary = rocheColors.accentEcru,
            onTertiary = Color.White,
            error = rocheColors.accentIndianRed,
            onError = Color.White,
            background = rocheColors.background,
            onBackground = rocheColors.textPrimary,
            surface = rocheColors.surface,
            onSurface = rocheColors.textPrimary,
            surfaceVariant = rocheColors.surfaceElevated,
            onSurfaceVariant = rocheColors.textSecondary,
            surfaceContainerLowest = LightSurfaceContainerLowest,
            surfaceContainerLow = rocheColors.surface,
            surfaceContainer = LightSurfaceContainer,
            surfaceContainerHigh = LightSurfaceContainerHigh,
            surfaceContainerHighest = rocheColors.surfaceElevated,
            outline = rocheColors.controlOutline,
            outlineVariant = rocheColors.border,
        )
    }

private const val EDITORIAL_FONT_FEATURES = "kern, liga"
private const val TABULAR_NUMS_FEATURE = "tnum"

private val RocheTitleSmallStyle =
    TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    )

private val RocheBodyLargeStyle =
    TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontFeatureSettings = EDITORIAL_FONT_FEATURES,
    )

private val RocheBodyMediumStyle =
    TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontFeatureSettings = EDITORIAL_FONT_FEATURES,
    )

private val RocheBodySmallStyle =
    TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.5.sp,
        lineHeight = 18.sp,
    )

private val RocheLabelLargeStyle =
    TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.5.sp,
        lineHeight = 18.sp,
    )

private val RocheLabelMediumStyle =
    TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    )

private val RocheLabelSmallStyle =
    TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontFeatureSettings = TABULAR_NUMS_FEATURE,
    )

private val HeadlineMediumSize = 26.sp
private val HeadlineMediumLineHeight = 32.sp
private val HeadlineMediumTracking = (-0.25).sp
private val HeadlineSmallSize = 22.sp
private val HeadlineSmallLineHeight = 28.sp
private val HeadlineSmallTracking = (-0.2).sp
private val TitleLargeSize = 19.sp
private val TitleLargeLineHeight = 25.sp
private val TitleLargeTracking = (-0.1).sp
private val TitleMediumSize = 16.sp
private val TitleMediumLineHeight = 22.sp

private fun buildTypography(headlineFamily: FontFamily): Typography =
    Typography(
        headlineMedium =
            TextStyle(
                fontFamily = headlineFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = HeadlineMediumSize,
                lineHeight = HeadlineMediumLineHeight,
                letterSpacing = HeadlineMediumTracking,
                fontFeatureSettings = EDITORIAL_FONT_FEATURES,
            ),
        headlineSmall =
            TextStyle(
                fontFamily = headlineFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = HeadlineSmallSize,
                lineHeight = HeadlineSmallLineHeight,
                letterSpacing = HeadlineSmallTracking,
                fontFeatureSettings = EDITORIAL_FONT_FEATURES,
            ),
        titleLarge =
            TextStyle(
                fontFamily = headlineFamily,
                fontWeight = FontWeight.Medium,
                fontSize = TitleLargeSize,
                lineHeight = TitleLargeLineHeight,
                letterSpacing = TitleLargeTracking,
                fontFeatureSettings = EDITORIAL_FONT_FEATURES,
            ),
        titleMedium =
            TextStyle(
                fontFamily = headlineFamily,
                fontWeight = FontWeight.Medium,
                fontSize = TitleMediumSize,
                lineHeight = TitleMediumLineHeight,
                fontFeatureSettings = EDITORIAL_FONT_FEATURES,
            ),
        titleSmall = RocheTitleSmallStyle,
        bodyLarge = RocheBodyLargeStyle,
        bodyMedium = RocheBodyMediumStyle,
        bodySmall = RocheBodySmallStyle,
        labelLarge = RocheLabelLargeStyle,
        labelMedium = RocheLabelMediumStyle,
        labelSmall = RocheLabelSmallStyle,
    )

package com.solomonprime.android.ui

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.solomonprime.android.R

/**
 * SolomonPrime @tactical_cyan_hud Mobile Design Tokens (synchronized with ui/src/styles/design-tokens.css).
 * Replaces legacy light/red/LCARS palettes across all Android Compose views & Tricorder Prime modules.
 */
object SolomonPrimeTokens {
  // Canonical palette hex values
  const val HEX_OBSIDIAN = "#060B12"
  const val HEX_SLATE_GLASS = "#0D1924"
  const val HEX_CYAN = "#00E5FF"
  const val HEX_STEEL_BLUE = "#5B738C"
  const val HEX_STATUS_MINT = "#5CC896"
  const val HEX_STATUS_WARN = "#FFB020"
  const val HEX_STATUS_ERROR = "#FF3B5C"

  val Obsidian = Color(0xFF060B12)
  val ObsidianPure = Color(0xFF000000)
  val SlateGlass = Color(0xFF0D1924)
  val SlateGlassElevated = Color(0xE00D1924)
  val Cyan = Color(0xFF00E5FF)
  val CyanSoft = Color(0x3300E5FF)
  val CyanHairline = Color(0x8C00E5FF)
  val SteelBlue = Color(0xFF5B738C)
  val SteelHairline = Color(0x575B738C)
  val StatusMint = Color(0xFF5CC896)
  val StatusMintSoft = Color(0x245CC896)
  val StatusWarn = Color(0xFFFFB020)
  val StatusWarnSoft = Color(0x24FFB020)
  val StatusError = Color(0xFFFF3B5C)
  val StatusErrorSoft = Color(0x26FF3B5C)
  val TextPrimary = Color(0xFFE6F1FF)
  val TextSecondary = Color(0xFF9BB2C9)
  val TextMuted = Color(0xFF6F87A0)

  val CornerRadiusSharp = 2.dp
  val TickSize = 4.dp
  val BorderHairline = 1.dp

  val HeadingFontFamily: FontFamily =
    FontFamily(
      Font(resId = R.font.manrope_600_semibold, weight = FontWeight.SemiBold),
      Font(resId = R.font.manrope_700_bold, weight = FontWeight.Bold),
    )

  val MonoTabularFontFamily: FontFamily = FontFamily.Monospace

  val SectionHeadingStyle =
    TextStyle(
      fontFamily = HeadingFontFamily,
      fontWeight = FontWeight.SemiBold,
      fontSize = 13.sp,
      lineHeight = 16.sp,
      letterSpacing = 1.4.sp,
    )

  val TabularReadoutStyle =
    TextStyle(
      fontFamily = MonoTabularFontFamily,
      fontWeight = FontWeight.Medium,
      fontSize = 13.sp,
      lineHeight = 18.sp,
      fontFeatureSettings = "tnum",
    )

  val TabularMetricLargeStyle =
    TextStyle(
      fontFamily = MonoTabularFontFamily,
      fontWeight = FontWeight.Bold,
      fontSize = 20.sp,
      lineHeight = 24.sp,
      fontFeatureSettings = "tnum",
    )
}

// Legacy semantic token bindings mapped strictly to @tactical_cyan_hud (zero white/red leftovers)
internal val mobileBackgroundGradient =
  Brush.verticalGradient(
    listOf(
      SolomonPrimeTokens.Obsidian,
      SolomonPrimeTokens.SlateGlass,
      SolomonPrimeTokens.Obsidian,
    ),
  )

internal val mobileSurface = SolomonPrimeTokens.SlateGlass
internal val mobileSurfaceStrong = SolomonPrimeTokens.SlateGlassElevated
internal val mobileBorder = SolomonPrimeTokens.SteelHairline
internal val mobileBorderStrong = SolomonPrimeTokens.CyanHairline
internal val mobileText = SolomonPrimeTokens.TextPrimary
internal val mobileTextSecondary = SolomonPrimeTokens.TextSecondary
internal val mobileTextTertiary = SolomonPrimeTokens.TextMuted
internal val mobileAccent = SolomonPrimeTokens.Cyan
internal val mobileAccentSoft = SolomonPrimeTokens.CyanSoft
internal val mobileSuccess = SolomonPrimeTokens.StatusMint
internal val mobileSuccessSoft = SolomonPrimeTokens.StatusMintSoft
internal val mobileWarning = SolomonPrimeTokens.StatusWarn
internal val mobileWarningSoft = SolomonPrimeTokens.StatusWarnSoft
internal val mobileDanger = SolomonPrimeTokens.StatusError
internal val mobileDangerSoft = SolomonPrimeTokens.StatusErrorSoft
internal val mobileCodeBg = SolomonPrimeTokens.Obsidian
internal val mobileCodeText = SolomonPrimeTokens.TextPrimary

internal val mobileFontFamily =
  FontFamily(
    Font(resId = R.font.manrope_400_regular, weight = FontWeight.Normal),
    Font(resId = R.font.manrope_500_medium, weight = FontWeight.Medium),
    Font(resId = R.font.manrope_600_semibold, weight = FontWeight.SemiBold),
    Font(resId = R.font.manrope_700_bold, weight = FontWeight.Bold),
  )

internal val mobileTitle1 =
  TextStyle(
    fontFamily = SolomonPrimeTokens.HeadingFontFamily,
    fontWeight = FontWeight.SemiBold,
    fontSize = 22.sp,
    lineHeight = 28.sp,
    letterSpacing = 1.2.sp,
  )

internal val mobileTitle2 =
  TextStyle(
    fontFamily = SolomonPrimeTokens.HeadingFontFamily,
    fontWeight = FontWeight.SemiBold,
    fontSize = 18.sp,
    lineHeight = 24.sp,
    letterSpacing = 1.0.sp,
  )

internal val mobileHeadline =
  TextStyle(
    fontFamily = SolomonPrimeTokens.HeadingFontFamily,
    fontWeight = FontWeight.SemiBold,
    fontSize = 15.sp,
    lineHeight = 20.sp,
    letterSpacing = 0.8.sp,
  )

internal val mobileBody =
  TextStyle(
    fontFamily = mobileFontFamily,
    fontWeight = FontWeight.Normal,
    fontSize = 14.sp,
    lineHeight = 20.sp,
  )

internal val mobileCallout =
  TextStyle(
    fontFamily = mobileFontFamily,
    fontWeight = FontWeight.Medium,
    fontSize = 13.sp,
    lineHeight = 18.sp,
  )

internal val mobileCaption1 =
  TextStyle(
    fontFamily = SolomonPrimeTokens.MonoTabularFontFamily,
    fontWeight = FontWeight.Medium,
    fontSize = 11.sp,
    lineHeight = 15.sp,
    letterSpacing = 0.4.sp,
    fontFeatureSettings = "tnum",
  )

internal val mobileCaption2 =
  TextStyle(
    fontFamily = SolomonPrimeTokens.MonoTabularFontFamily,
    fontWeight = FontWeight.Medium,
    fontSize = 10.sp,
    lineHeight = 14.sp,
    letterSpacing = 0.6.sp,
    fontFeatureSettings = "tnum",
  )

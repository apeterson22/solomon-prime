package com.solomonprime.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val SolomonPrimeDarkScheme =
  darkColorScheme(
    primary = SolomonPrimeTokens.Cyan,
    onPrimary = SolomonPrimeTokens.Obsidian,
    primaryContainer = SolomonPrimeTokens.SlateGlass,
    onPrimaryContainer = SolomonPrimeTokens.Cyan,
    secondary = SolomonPrimeTokens.SteelBlue,
    onSecondary = SolomonPrimeTokens.TextPrimary,
    secondaryContainer = SolomonPrimeTokens.SlateGlass,
    onSecondaryContainer = SolomonPrimeTokens.TextPrimary,
    tertiary = SolomonPrimeTokens.StatusMint,
    onTertiary = SolomonPrimeTokens.Obsidian,
    background = SolomonPrimeTokens.Obsidian,
    onBackground = SolomonPrimeTokens.TextPrimary,
    surface = SolomonPrimeTokens.SlateGlass,
    onSurface = SolomonPrimeTokens.TextPrimary,
    surfaceVariant = SolomonPrimeTokens.Obsidian,
    onSurfaceVariant = SolomonPrimeTokens.TextSecondary,
    outline = SolomonPrimeTokens.SteelBlue,
    outlineVariant = SolomonPrimeTokens.SteelHairline,
    error = SolomonPrimeTokens.StatusError,
    onError = SolomonPrimeTokens.TextPrimary,
  )

private val SolomonPrimeAmoledSafeScheme =
  SolomonPrimeDarkScheme.copy(
    background = SolomonPrimeTokens.ObsidianPure,
    surface = SolomonPrimeTokens.Obsidian,
    surfaceVariant = SolomonPrimeTokens.ObsidianPure,
  )

@Composable
fun SolomonPrimeTheme(
  amoledSafeMode: Boolean = false,
  content: @Composable () -> Unit,
) {
  val scheme = if (amoledSafeMode) SolomonPrimeAmoledSafeScheme else SolomonPrimeDarkScheme
  MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun overlayContainerColor(): Color = SolomonPrimeTokens.SlateGlassElevated

@Composable
fun overlayIconColor(): Color = SolomonPrimeTokens.Cyan

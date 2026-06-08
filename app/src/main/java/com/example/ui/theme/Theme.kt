package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val MinimalColorScheme =
  lightColorScheme(
    primary = MinimalPrimary,
    onPrimary = MinimalOnPrimary,
    primaryContainer = MinimalPrimaryContainer,
    onPrimaryContainer = MinimalOnPrimaryContainer,
    secondary = MinimalSecondary,
    secondaryContainer = MinimalSecondaryContainer,
    onSecondaryContainer = MinimalOnSecondaryContainer,
    background = MinimalBg,
    surface = MinimalSurface,
    onBackground = MinimalTextPrimary,
    onSurface = MinimalTextPrimary,
    outline = MinimalOutline,
    outlineVariant = MinimalOutlineVariant,
    tertiary = MinimalTertiary,
    onTertiary = Color.White
  )

@Composable
fun MyApplicationTheme(
  darkTheme: Boolean = false, // Default to light clean minimalism theme as requested
  dynamicColor: Boolean = false, // Enforce our meticulous Clean Minimalism styling
  content: @Composable () -> Unit,
) {
  // Use the beautifully crafted Clean Minimalism scheme
  val colorScheme = MinimalColorScheme

  MaterialTheme(colorScheme = colorScheme, typography = Typography, content = content)
}

package com.turingmirror.rvcmobile.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object RvcTokens {
    val AccentLight = Color(0xFF1289F0)
    val AccentDark = Color(0xFF4AA3F0)
    val InkLight = Color(0xFF1E242B)
    val InkMutedLight = Color(0xFF5D6874)
    val InkDark = Color(0xFFE4E9EF)
    val InkMutedDark = Color(0xFFA9B3BE)
    val BgLight = Color(0xFFF4F6F8)
    val SurfaceLight = Color(0xFFFFFFFF)
    val StageLight = Color(0xFFE8F4FD)
    val HairlineLight = Color(0x1A1E242B)
    val LineLight = Color(0x241E242B)
    val BgDark = Color(0xFF171B22)
    val SurfaceDark = Color(0xFF1F242D)
    val StageDark = Color(0xFF1E2837)
    val HairlineDark = Color(0x24E8F0F8)
    val LineDark = Color(0x38E8F0F8)
}

private val LightColors: ColorScheme = lightColorScheme(
    primary = RvcTokens.AccentLight,
    onPrimary = Color.White,
    primaryContainer = RvcTokens.StageLight,
    onPrimaryContainer = RvcTokens.InkLight,
    background = RvcTokens.BgLight,
    onBackground = RvcTokens.InkLight,
    surface = RvcTokens.SurfaceLight,
    onSurface = RvcTokens.InkLight,
    surfaceVariant = RvcTokens.StageLight,
    onSurfaceVariant = RvcTokens.InkMutedLight,
    outline = RvcTokens.LineLight,
    outlineVariant = RvcTokens.HairlineLight,
    secondaryContainer = RvcTokens.StageLight,
    onSecondaryContainer = RvcTokens.InkLight
)

private val DarkColors: ColorScheme = darkColorScheme(
    primary = RvcTokens.AccentDark,
    onPrimary = Color(0xFF0F1319),
    primaryContainer = RvcTokens.StageDark,
    onPrimaryContainer = RvcTokens.InkDark,
    background = RvcTokens.BgDark,
    onBackground = RvcTokens.InkDark,
    surface = RvcTokens.SurfaceDark,
    onSurface = RvcTokens.InkDark,
    surfaceVariant = RvcTokens.StageDark,
    onSurfaceVariant = RvcTokens.InkMutedDark,
    outline = RvcTokens.LineDark,
    outlineVariant = RvcTokens.HairlineDark,
    secondaryContainer = RvcTokens.StageDark,
    onSecondaryContainer = RvcTokens.InkDark
)

private val RvcShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(14.dp),
    extraLarge = RoundedCornerShape(20.dp)
)

@Composable
fun RvcTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        shapes = RvcShapes,
        content = content
    )
}

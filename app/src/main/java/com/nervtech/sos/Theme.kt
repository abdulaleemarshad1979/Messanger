package com.nervtech.sos

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.foundation.layout.size

// Tokens copied from the nervtech.in stylesheet (styles.css :root).
object Nerv {
    val Bg = Color(0xFF0D1013)
    val Panel = Color(0xFF14181C)
    val Ink = Color(0xFFF2F2F2)
    val Body = Color(0xFFBDBDBD)
    val Mute = Color(0xFF8B949E)
    val Hairline = Color(0xFF3D3A39)
    val Accent = Color(0xFFFA5C19)
    val OnAccent = Color(0xFF101010)
    val Danger = Color(0xFFC62828) // SOS stays red: emergency meaning beats brand orange
    val Ok = Color(0xFF16301F)
    val Warn = Color(0xFF3A2A12)
}

private val scheme = darkColorScheme(
    primary = Nerv.Accent, onPrimary = Nerv.OnAccent,
    background = Nerv.Bg, onBackground = Nerv.Ink,
    surface = Nerv.Bg, onSurface = Nerv.Ink,
    surfaceVariant = Nerv.Panel, onSurfaceVariant = Nerv.Body,
    surfaceContainerHighest = Nerv.Panel,
    outline = Nerv.Hairline, outlineVariant = Nerv.Hairline,
    error = Color(0xFFFF6B5E),
)

@Composable
fun NervTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = scheme,
    shapes = Shapes(RoundedCornerShape(4.dp), RoundedCornerShape(6.dp), RoundedCornerShape(8.dp), RoundedCornerShape(12.dp), RoundedCornerShape(12.dp)),
    content = content,
)

// The N + orange slash from favicon.svg, drawn from its path data.
@Composable
fun NervMark(modifier: Modifier = Modifier) {
    val n = PathParser().parsePathString("M0 20H76L212 154V110L276 50V252H206L70 109H27L84 172V252H0Z").toPath()
    val slash = PathParser().parsePathString("M162 66L227 1H295L230 66Z").toPath()
    Canvas(modifier) {
        val s = size.width / 296f
        scale(s, s, pivot = Offset.Zero) {
            drawPath(n, Nerv.Ink)
            drawPath(slash, Nerv.Accent)
        }
    }
}

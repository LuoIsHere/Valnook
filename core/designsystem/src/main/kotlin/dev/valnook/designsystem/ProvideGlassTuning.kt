package dev.valnook.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import dev.valnook.domain.model.GlassTuning

/**
 * Draws [content] with the liquid glass tuned as [tuning]: its material, and under the liquid style its motion; the
 * classic style keeps its own calm springs. Every glass control reads both from here, so one tuning moves them all.
 */
@Composable
fun ProvideGlassTuning(tuning: GlassTuning, content: @Composable () -> Unit) {
    val liquid = LocalGlassStyle.current == GlassStyle.Liquid
    val spec = remember(tuning) { LiquidGlassSpec.of(tuning) }
    val springs = remember(tuning, liquid) { MotionSprings(if (liquid) GlassMotion.of(tuning) else GlassMotion.Classic) }
    CompositionLocalProvider(LocalLiquidGlassSpec provides spec, LocalMotionSprings provides springs, content = content)
}

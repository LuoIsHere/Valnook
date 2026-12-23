package dev.valnook.designsystem

import dev.valnook.domain.model.GlassTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionSpringsTest {
    @Test fun classic_fold_has_no_overshoot() {
        val motion = GlassMotion.Classic
        assertEquals(1f, motion.foldDamping, 0.0001f)
        assertEquals(MotionSprings.FOLD_STIFFNESS, motion.foldStiffness, 0.0001f)
    }

    @Test fun liquid_glass_fold_follows_indicator_with_bounce() {
        val standard = GlassMotion.of(GlassTuning.STANDARD)
        assertTrue("Expected bouncy damping under standard preset, got ${standard.foldDamping}", standard.foldDamping < 0.75f)
        assertTrue("Expected fold damping above indicator damping", standard.foldDamping > standard.indicatorDamping)
        assertEquals(standard.indicatorStiffness * 0.85f, standard.foldStiffness, 0.01f)

        val light = GlassMotion.of(GlassTuning.LIGHT)
        assertTrue("Expected light preset to be calmer than standard", light.foldDamping > standard.foldDamping)
    }

    @Test fun fold_overshoot_scale_preserves_direction_and_caps_bounds() {
        assertEquals(1f to 1f, foldOvershootScale(0f))

        val (collapseX, collapseY) = foldOvershootScale(0.08f)
        assertTrue(collapseX < 1f)
        assertTrue(collapseY > 1f)

        val (expandX, expandY) = foldOvershootScale(-0.08f)
        assertTrue(expandX > 1f && expandX <= 1.045f)
        assertTrue(expandY < 1f && expandY >= 0.94f)

        val (hugeCollapseX, hugeCollapseY) = foldOvershootScale(1f)
        assertEquals(0.90f, hugeCollapseX, 0.0001f)
        assertEquals(1.08f, hugeCollapseY, 0.0001f)

        val (hugeExpandX, hugeExpandY) = foldOvershootScale(-1f)
        assertEquals(1.045f, hugeExpandX, 0.0001f)
        assertEquals(0.94f, hugeExpandY, 0.0001f)
    }
}

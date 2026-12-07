package dev.valnook.feature.wallet

import androidx.compose.runtime.MonotonicFrameClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class WalletSceneMotionTest {
    @Test fun frame_clamps_structural_values_and_keeps_the_visible_bounce() {
        val past=walletSceneFrame(1.15f,1.1f,1.1f,1.2f)
        // Back cards never fold past the detail, the panel never rises above its place and the glow never brightens.
        assertEquals(1f,past.backFold,0f)
        assertEquals(1f,past.frontOffset,0f)
        assertEquals(0f,past.panelOffset,0f)
        assertEquals(1f,past.glow,0f)
        val under=walletSceneFrame(-.08f,-.06f,-.05f,-.1f)
        assertEquals(0f,under.backFold,0f)
        assertEquals(1f,under.panelOffset,0f)
        assertEquals(0f,under.glow,0f)
        // A card that runs past its slot shows it: the front cards dip below theirs and the lip behind opens.
        assertEquals(-.06f,under.frontOffset,.0001f)
        assertEquals(.08f,under.lipExtra,.0001f)
        val far=walletSceneFrame(-.5f,-.5f,0f,0f)
        assertEquals(.2f,far.lipExtra,.0001f)
        assertEquals(-.1f,far.frontOffset,.0001f)
        assertEquals(0f,walletSceneFrame(1f,1f,1f,1f).reveal,0f)
        assertEquals(1f,walletSceneFrame(.75f,1f,1f,1f).reveal,.0001f)
        assertEquals(1f,WalletSceneFrame.Rest.reveal,0f)
        for(step in -10..110) {
            val value=step/100f
            val frame=walletSceneFrame(value,value,value,value)
            for(share in listOf(frame.backFold,frame.panelOffset,frame.glow,frame.backBlur,frame.frontBlur,
                frame.contentAlpha,frame.reveal)) assertTrue("$value",share in 0f..1f)
            assertTrue(frame.frontOffset>=-.1f)
            assertEquals(value<0f,frame.lipExtra>0f)
        }
    }

    @Test fun opening_and_return_end_on_their_targets() = runTest {
        val state=WalletSceneState(open=false)
        var opened=false
        launch(frames()) { state.enter();opened=true }
        advanceTimeBy(80);runCurrent()
        assertFalse(state.ready)
        // The card moves first; the panel and the glow wait for it.
        assertTrue(state.card.value>0f)
        assertEquals(0f,state.panel.value,0f)
        assertEquals(0f,state.glow.value,0f)
        advanceUntilIdle()
        assertTrue(opened);assertTrue(state.ready)
        val open=state.frame
        assertEquals(1f,open.backFold,.001f)
        assertEquals(1f,open.frontOffset,.001f)
        assertEquals(0f,open.panelOffset,.001f)
        assertEquals(1f,open.glow,.001f)
        assertEquals(1f,open.contentAlpha,.001f)

        var left=false
        launch(frames()) { state.leave();left=true }
        advanceTimeBy(80);runCurrent()
        assertFalse(state.ready)
        advanceUntilIdle()
        assertTrue(left);assertTrue(state.ready)
        val closed=state.frame
        assertEquals(0f,closed.backFold,.001f)
        assertEquals(0f,closed.frontOffset,.001f)
        assertEquals(1f,closed.panelOffset,.001f)
        assertEquals(0f,closed.glow,.001f)
        assertEquals(0f,closed.lipExtra,.001f)

        state.snap(open=true)
        assertTrue(state.ready)
        assertEquals(0f,state.frame.panelOffset,0f)
    }

    @Test fun reduced_motion_jumps_to_the_end_at_once() = runTest {
        // No frame clock here: waiting for a single frame would fail the test.
        val state=WalletSceneState(open=false,reduced=true)
        state.enter()
        assertTrue(state.ready)
        assertEquals(walletSceneFrame(1f,1f,1f,1f),state.frame)
        state.leave()
        assertTrue(state.ready)
        assertEquals(WalletSceneFrame.Rest,state.frame)
        assertEquals(0L,currentTime)
    }

    @Test fun blur_is_zero_at_both_ends() {
        for(frame in listOf(WalletSceneFrame.Rest,walletSceneFrame(1f,1f,1f,1f),walletSceneFrame(1.1f,1.05f,1f,1f),
            walletSceneFrame(-.05f,-.05f,0f,0f))) {
            assertEquals(0f,frame.backBlur,0f)
            assertEquals(0f,frame.frontBlur,0f)
        }
        val moving=walletSceneFrame(.5f,.3f,.2f,0f)
        assertTrue(moving.backBlur>0f)
        assertTrue(moving.frontBlur>0f)
    }

    private fun TestScope.frames()=object:MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame:(Long)->R):R {
            delay(16);return onFrame(testScheduler.currentTime*1_000_000)
        }
    }
}

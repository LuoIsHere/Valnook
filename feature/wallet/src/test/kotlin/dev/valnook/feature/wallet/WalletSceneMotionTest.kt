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
import kotlin.math.abs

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

    @Test fun the_back_and_front_cards_draw_from_their_own_channel_alone() = runTest {
        val state=WalletSceneState(open=false)
        var done=false
        launch(frames()){state.enter();state.leave();done=true}
        var frames=0
        while(!done) {
            advanceTimeBy(16);runCurrent()
            val all=state.frame;val back=state.backFrame;val front=state.frontFrame
            assertEquals(all.backFold,back.backFold,0f);assertEquals(all.lipExtra,back.lipExtra,0f)
            assertEquals(all.backBlur,back.backBlur,0f)
            assertEquals(all.frontOffset,front.frontOffset,0f);assertEquals(all.frontBlur,front.frontBlur,0f)
            check(++frames<400){"The motion never ended"}
        }
    }

    @Test fun cards_blur_and_the_panel_content_fades_while_they_move() = runTest {
        val state=WalletSceneState(open=false)
        val opening=record(state){enter()}.map{it.frame}
        val leaving=record(state){leave()}.map{it.frame}
        for(trace in listOf(opening,leaving)) {
            assertTrue(trace.maxOf{it.backBlur}>.5f)
            assertTrue(trace.maxOf{it.frontBlur}>.5f)
            assertEquals(0f,trace.last().backBlur,0f)
            assertEquals(0f,trace.last().frontBlur,0f)
        }
        // The content only ever fades one way per direction, so it never flickers.
        assertTrue(opening.map{it.contentAlpha}.zipWithNext().all{(a,b)->b>=a})
        assertTrue(leaving.map{it.contentAlpha}.zipWithNext().all{(a,b)->b<=a})
        assertEquals(1f,opening.last().contentAlpha,0f)
        assertEquals(0f,leaving.last().contentAlpha,0f)
    }

    @Test fun an_opening_card_stops_on_its_place_without_running_past_it() = runTest {
        val samples=record(WalletSceneState(open=false)){enter()}
        val cards=samples.map{it.card}
        assertTrue("$cards",cards.all{it<=1f}&&cards.zipWithNext().all{(a,b)->b>=a})
        assertEquals(1f,cards.last(),0f)
        assertTrue(samples.all{it.frame.backFold<=1f&&it.frame.panelOffset>=0f})
        assertTrue(samples.map{it.frame.panelOffset}.zipWithNext().all{(a,b)->b<=a})
        assertTrue(samples.filter{it.time>=750}.all{abs(it.card-1f)<=.01f})
        // The controls wake once the card has nearly settled, before the last tails end, and stay awake.
        val woke=samples.indexOfFirst{it.ready}
        assertTrue("${samples[woke].time}",samples[woke].time in 560L..880L)
        assertTrue(woke<samples.lastIndex)
        assertTrue(samples.drop(woke).all{it.ready})
    }

    @Test fun return_brings_the_front_cards_slightly_past_their_slots() = runTest {
        val samples=record(WalletSceneState(open=true)){leave()}
        val lowest=samples.minOf{it.frame.frontOffset}
        assertTrue("$lowest",lowest in -.05f..-.005f)
        assertEquals(0f,samples.last().frame.frontOffset,0f)
        // The card runs past its slot as well, and the lip behind it opens to cover that way.
        assertTrue(samples.any{it.frame.lipExtra>0f})
        assertEquals(0f,samples.last().frame.lipExtra,0f)
        assertTrue(samples.dropLast(1).none{it.ready})
        assertTrue(samples.last().ready)
    }

    @Test fun glow_changes_slowly_in_both_directions() = runTest {
        val state=WalletSceneState(open=false)
        val opening=listOf(0f)+record(state){enter()}.map{it.frame.glow}
        val leaving=listOf(1f)+record(state){leave()}.map{it.frame.glow}
        for(trace in listOf(opening,leaving)) {
            // Two frames apart, as the device test samples it.
            assertTrue("$trace",(2 until trace.size).all{abs(trace[it]-trace[it-2])<=.3f})
        }
        assertEquals(1f,opening.last(),0f)
        assertEquals(0f,leaving.last(),0f)
    }

    @Test fun return_runs_from_the_current_values_without_a_jump() = runTest {
        val state=WalletSceneState(open=false)
        val values=mutableListOf<Float>()
        val opening=launch(frames()){state.enter()}
        runCurrent()
        repeat(8){advanceTimeBy(16);runCurrent();values+=state.card.value}
        // What restarting the screen's effect does: the opening is cancelled and the return takes over.
        opening.cancel()
        values+=record(state){leave()}.map{it.card}
        val steps=values.zipWithNext{a,b->b-a}
        // From the hand-over on, no frame moves much further than the two before it.
        for(i in 7 until steps.size) assertTrue("$values",abs(steps[i])<=maxOf(abs(steps[i-1]),abs(steps[i-2]))+.02f)
        // The card keeps its speed for a moment and only then turns back.
        assertTrue("$values",values.drop(8).take(3).max()>values[7])
        assertEquals(0f,values.last(),0f)
        assertTrue(state.ready)
    }

    private class Sample(val time:Long,val card:Float,val frame:WalletSceneFrame,val ready:Boolean)

    /** Runs [motion] on the test frame clock and records the scene after each frame, timed from its start. */
    private fun TestScope.record(state:WalletSceneState,motion:suspend WalletSceneState.()->Unit):List<Sample> {
        val start=currentTime
        var done=false
        launch(frames()){state.motion();done=true}
        runCurrent()
        val samples=mutableListOf<Sample>()
        while(!done) {
            advanceTimeBy(16);runCurrent()
            samples+=Sample(currentTime-start,state.card.value,state.frame,state.ready)
            check(samples.size<200){"The motion never ended"}
        }
        return samples
    }

    private fun TestScope.frames()=object:MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame:(Long)->R):R {
            delay(16);return onFrame(testScheduler.currentTime*1_000_000)
        }
    }
}

package dev.valnook.feature.wallet

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.delay
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class WalletStackStretchTest {
    /** The cards cannot scroll any further this way. */
    private val atEnd:(Offset)->Offset={Offset.Zero}
    private val finger=NestedScrollSource.UserInput

    @Test fun a_finger_past_the_end_stretches_the_stack_and_takes_the_stretch_back_first() = runTest {
        val stretch=stretch()
        repeat(10){assertEquals(Offset(0f,20f),stretch.applyToScroll(Offset(0f,20f),finger,atEnd))}
        assertEquals(walletStretch(200f,160f,WalletMotion.STRETCH_RESISTANCE),stretch.offset,.01f)
        assertTrue(stretch.isInProgress)
        // Moving back, the stretch goes first; the cards scroll only once it is gone.
        val scrolled=mutableListOf<Float>()
        assertEquals(Offset(0f,-150f),stretch.applyToScroll(Offset(0f,-150f),finger){scrolled+=it.y;it})
        assertEquals(listOf(0f),scrolled)
        assertEquals(walletStretch(50f,160f,WalletMotion.STRETCH_RESISTANCE),stretch.offset,.01f)
        assertEquals(Offset(0f,-80f),stretch.applyToScroll(Offset(0f,-80f),finger){scrolled+=it.y;it})
        assertEquals(-30f,scrolled.last(),.01f)
        assertEquals(0f,stretch.offset,0f)
        assertFalse(stretch.isInProgress)
    }

    @Test fun a_fling_stops_at_the_end_without_stretching() = runTest {
        val stretch=stretch()
        assertEquals(Offset.Zero,stretch.applyToScroll(Offset(0f,-40f),NestedScrollSource.SideEffect,atEnd))
        assertEquals(0f,stretch.offset,0f)
    }

    @Test fun let_go_the_stack_springs_back_without_passing_its_end() = runTest {
        val stretch=stretch()
        repeat(10){stretch.applyToScroll(Offset(0f,30f),finger,atEnd)}
        var flung:Velocity?=null
        // Even a hard push back towards the end ends on it, and the cards do not fling.
        stretch.applyToFling(Velocity(0f,-6000f)){flung=it;Velocity.Zero}
        assertEquals(Velocity.Zero,flung)
        val trace=settle(stretch)
        assertTrue("$trace",trace.all{it>=0f})
        assertEquals(0f,trace.last(),0f)
    }

    @Test fun a_fling_that_hits_an_end_stretches_the_stack_briefly() = runTest {
        val stretch=stretch()
        // Flung towards the bottom: the cards take a quarter of the speed before they reach their end.
        stretch.applyToFling(Velocity(0f,-4000f)){Velocity(0f,-1000f)}
        val trace=settle(stretch)
        assertTrue("$trace",trace.min()<-10f&&trace.all{it<=0f&&it>-160f})
        assertEquals(0f,trace.last(),0f)
    }

    @Test fun a_finger_taking_hold_on_the_way_back_carries_on_from_where_the_stack_is() = runTest {
        val stretch=stretch()
        repeat(10){stretch.applyToScroll(Offset(0f,30f),finger,atEnd)}
        stretch.applyToFling(Velocity.Zero){Velocity.Zero}
        repeat(4){advanceTimeBy(16);runCurrent()}
        val caught=stretch.offset
        assertTrue(caught>0f)
        stretch.applyToScroll(Offset(0f,1f),finger,atEnd)
        repeat(10){advanceTimeBy(16);runCurrent()}
        assertTrue(stretch.offset>caught)
    }

    private fun TestScope.stretch()=WalletStackStretch(this+frames(),160f,1600f)

    /** Runs the way back frame by frame and records the stretch until it rests at the end. */
    private fun TestScope.settle(stretch:WalletStackStretch):List<Float> {
        val trace=mutableListOf<Float>()
        runCurrent()
        repeat(200) {
            advanceTimeBy(16);runCurrent();trace+=stretch.offset
            if(it>2&&stretch.offset==0f)return trace
        }
        error("The stretch never settled: $trace")
    }

    private fun TestScope.frames()=object:MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame:(Long)->R):R {
            delay(16);return onFrame(testScheduler.currentTime*1_000_000)
        }
    }
}

package dev.valnook.feature.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletStackMotionTest {
    @Test fun stationary_card_and_small_boundary_jitter_do_not_reorder() {
        assertEquals(2,walletDropIndex(120f,2,8,60f,8f))
        assertEquals(2,walletDropIndex(157f,2,8,60f,8f))
        assertEquals(3,walletDropIndex(159f,2,8,60f,8f))
        assertEquals(3,walletDropIndex(149f,3,8,60f,8f))
        assertEquals(2,walletDropIndex(141f,3,8,60f,8f))
    }
    @Test fun large_moves_and_edge_scrolling_reach_every_slot_without_overflow() {
        assertEquals(0,walletDropIndex(-500f,25,50,60f,8f))
        assertEquals(49,walletDropIndex(9000f,25,50,60f,8f))
        assertEquals(29,walletDropIndex(1740f,25,50,60f,8f))
    }
    @Test fun scrolled_cards_hold_at_the_top_edge_until_the_next_slot_covers_them() {
        assertEquals(0f,walletPinOffset(120f,0f),0f)
        assertEquals(0f,walletPinOffset(120f,120f),0f)
        assertEquals(30f,walletPinOffset(120f,150f),0f)
        assertFalse(walletPinCovered(120f,179f,60f))
        assertTrue(walletPinCovered(120f,180f,60f))
    }
    @Test fun a_stretch_follows_less_of_the_finger_the_further_it_goes_and_stays_under_its_limit() {
        val steps=(0..40).map{walletStretch(it*25f,160f,.55f)}
        assertEquals(0f,steps[0],0f)
        // The first step follows the finger by the resistance, and the share falls from there.
        assertEquals(.55f,walletStretch(1f,160f,.55f),.005f)
        val moves=steps.zipWithNext{a,b->b-a}
        assertTrue(moves.all{it>0f})
        assertTrue(moves.zipWithNext().all{(a,b)->b<a})
        assertTrue(walletStretch(100000f,160f,.55f)<160f)
        assertEquals(-steps[8],walletStretch(-200f,160f,.55f),0f)
        for(pull in listOf(-900f,-40f,0f,3f,250f,1200f))
            assertEquals(pull,walletStretchPull(walletStretch(pull,160f,.55f),160f,.55f),.01f*maxOf(1f,kotlin.math.abs(pull)))
    }
    @Test fun pulled_past_the_top_the_cards_fan_out_and_past_the_bottom_they_move_up_together() {
        val down=(0..4).map{walletStretchShift(40f,it,.25f)}
        assertEquals(listOf(40f,50f,60f,70f,80f),down)
        assertEquals(listOf(-40f,-40f,-40f),(0..2).map{walletStretchShift(-40f,it,.25f)})
        assertEquals(0f,walletStretchShift(0f,7,.25f),0f)
    }
}

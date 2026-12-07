package dev.valnook.feature.wallet

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.withSign

/** Fixed slots keep animated neighbours out of the drop target calculation. */
internal fun walletDropIndex(position:Float,current:Int,count:Int,step:Float,hysteresis:Float):Int {
    if(count==0||current !in 0 until count||step<=0f)return current
    val distance=position-current*step
    if(kotlin.math.abs(distance)<=step/2f+hysteresis)return current
    return (position/step).roundToInt().coerceIn(0,count-1)
}

/** Push that holds a card at the stack's top edge once scrolling would carry it above. */
internal fun walletPinOffset(position:Float,scroll:Float):Float=(scroll-position).coerceAtLeast(0f)

/** A held card is fully covered once the next slot has reached the top edge too. */
internal fun walletPinCovered(position:Float,scroll:Float,step:Float):Boolean=scroll-position>=step

/**
 * How far the stack has moved for [pull] px of finger travel past one of its ends, with the sign of [pull]. It never
 * reaches [limit], and the further the finger goes the less each step moves it; the first step moves it [resistance]
 * of the way.
 */
internal fun walletStretch(pull:Float,limit:Float,resistance:Float):Float {
    if(limit<=0f||resistance<=0f)return 0f
    return (limit*(1f-1f/(abs(pull)*resistance/limit+1f))).withSign(pull)
}

/** The finger travel that [walletStretch] turns into [stretch], so a pull can carry on from any stretch. */
internal fun walletStretchPull(stretch:Float,limit:Float,resistance:Float):Float {
    if(limit<=0f||resistance<=0f)return 0f
    val share=(abs(stretch)/limit).coerceAtMost(.999f)
    return (limit/resistance*(1f/(1f-share)-1f)).withSign(stretch)
}

/**
 * How far the card at [index] (0 at the top) moves while the stack is stretched by [stretch]. Pulled down past the
 * top every card drops, each one [spread] of the stretch further than the one above it, so the gaps open; pulled up
 * past the bottom the cards carry on up together.
 */
internal fun walletStretchShift(stretch:Float,index:Int,spread:Float):Float=
    if(stretch>0f)stretch*(1f+index*spread) else stretch

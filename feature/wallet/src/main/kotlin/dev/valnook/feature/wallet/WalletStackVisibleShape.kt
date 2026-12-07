package dev.valnook.feature.wallet

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Keep only the exposed lip; a zero gap fully hides a card behind its neighbour.
 *
 * By default the lip reaches up to [overlap] under the neighbour's top edge, where the opaque neighbour covers it.
 * Ending exactly on that edge, the two anti-aliased edges would each let part of the page through, a thin light line
 * between moving cards. Each edge blends up to a pixel, so 2dp is at least two pixels at any density. A lip drawn
 * over its neighbour instead takes no overlap, or it would hide the neighbour's top edge.
 */
internal class WalletStackVisibleShape(private val hasNext:Boolean,private val gapFraction:Float=1f,
    private val overlap:Dp=2.dp):Shape {
    override fun createOutline(size:Size,layoutDirection:LayoutDirection,density:Density):Outline=
        Outline.Generic(path(size,density))

    fun path(size:Size,density:Density):Path {
        val radius=with(density){18.dp.toPx()}
        val face=Path().apply{addRoundRect(RoundRect(0f,0f,size.width,size.height,CornerRadius(radius)))}
        if(!hasNext)return face
        val gap=with(density){60.dp.toPx()}*gapFraction.coerceAtLeast(0f)
        // Never more than the gap itself: a card folded flat behind its neighbour stays fully hidden.
        val peek=gap+minOf(gap,with(density){overlap.toPx()})
        val front=Path().apply{addRoundRect(RoundRect(0f,peek,size.width,peek+size.height,CornerRadius(radius)))}
        return Path.combine(PathOperation.Difference,face,front)
    }
}

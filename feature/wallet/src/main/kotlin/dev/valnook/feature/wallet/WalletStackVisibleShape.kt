package dev.valnook.feature.wallet

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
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
 *
 * Equal by its values: a graphics layer builds a new outline, with a new native path, whenever its shape is not equal
 * to the last one, and the back cards make a new shape each time their layer runs.
 */
internal data class WalletStackVisibleShape(private val hasNext:Boolean,private val gapFraction:Float=1f,
    private val overlap:Dp=2.dp):Shape {
    override fun createOutline(size:Size,layoutDirection:LayoutDirection,density:Density):Outline=
        Outline.Generic(path(size,density))

    fun path(size:Size,density:Density):Path {
        // As a rounded rectangle does, corners too large for the card shrink to fit it.
        val radius=minOf(with(density){18.dp.toPx()},size.width/2f,size.height/2f)
        val face=Path().apply{addRoundRect(RoundRect(0f,0f,size.width,size.height,CornerRadius(radius)))}
        if(!hasNext)return face
        val gap=with(density){60.dp.toPx()}*gapFraction.coerceAtLeast(0f)
        // Never more than the gap itself: a card folded flat behind its neighbour stays fully hidden.
        val peek=gap+minOf(gap,with(density){overlap.toPx()})
        if(peek<=0f)return Path()
        if(peek>=size.height)return face
        // The lip is the card less the neighbour's card, the same outline [peek] lower. While the neighbour's top corners
        // end above the card's bottom corners, the lip is drawn edge by edge: the card's top outline, then the
        // neighbour's top outline back. A path difference of the two outlines would go wrong for the thinnest lips,
        // a fraction of a pixel tall, where the two bottom outlines nearly coincide: Skia's path ops then return the
        // whole band of the bottom corners too, and that band shows across the card in front.
        if(peek<=size.height-2f*radius)return Path().apply {
            val w=size.width;val d=2f*radius
            moveTo(0f,peek+radius)
            lineTo(0f,radius)
            arcTo(Rect(0f,0f,d,d),180f,90f,false)
            lineTo(w-radius,0f)
            arcTo(Rect(w-d,0f,w,d),270f,90f,false)
            lineTo(w,peek+radius)
            arcTo(Rect(w-d,peek,w,peek+d),0f,-90f,false)
            lineTo(radius,peek)
            arcTo(Rect(0f,peek,d,peek+d),270f,-90f,false)
            close()
        }
        // Taller lips keep the two bottom outlines far apart, where the path difference is exact.
        val front=Path().apply{addRoundRect(RoundRect(0f,peek,size.width,peek+size.height,CornerRadius(radius)))}
        return Path.combine(PathOperation.Difference,face,front)
    }
}

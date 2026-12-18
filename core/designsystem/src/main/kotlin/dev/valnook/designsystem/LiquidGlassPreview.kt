package dev.valnook.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import dev.valnook.domain.model.GlassTuning

/**
 * A small page drawn in liquid glass tuned as [tuning], whatever the app's style is now: a list that scrolls under a
 * navigation bar of [tabs] (icon and name) and a round button, with a liquid card on top of the list. Everything moves
 * as it does in the app: the finger can scroll the list, take the bar's indicator and press the button, and nothing
 * else happens. The rows are shapes, not text, so the preview says nothing of anyone's data. Read out as [description].
 */
@Composable
fun LiquidGlassPreview(tuning: GlassTuning, tabs: List<Pair<Int, String>>, description: String,
    modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val backdrop = rememberGlassBackdrop()
    var chosen by remember { mutableIntStateOf(0) }
    CompositionLocalProvider(LocalGlassStyle provides GlassStyle.Liquid) {
        ProvideGlassTuning(tuning) {
            Box(modifier.clip(PreviewShape).border(1.dp, colors.outlineVariant, PreviewShape)
                .clearAndSetSemantics {
                    contentDescription = description
                    testTag = "glass-preview"
                }) {
                GlassPage(backdrop, Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .padding(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 96.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        GlassCard(prominent = true) { SampleLines(Modifier.padding(16.dp)) }
                        Box(Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(16.dp))
                            .background(Brush.horizontalGradient(SampleHues)))
                        repeat(SAMPLE_ROWS) { row -> SampleRow(SampleHues[row % SampleHues.size]) }
                    }
                }
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(10.dp),
                    horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassSurface(Modifier.size(48.dp), shape = CircleShape, backdrop = backdrop, onClick = {}) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            FaIcon(FaIcons.plus, null, Modifier.size(20.dp))
                        }
                    }
                    NavigationCapsule(tabs.indices.toList(), chosen, { chosen = it }, { tabs[it].first },
                        { tabs[it].second }, backdrop = backdrop, slots = tabs.size)
                }
            }
        }
    }
}

/** A row of a list, as shapes: a coloured circle, a name and a note, and a figure at the end. */
@Composable
private fun SampleRow(hue: Color) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(32.dp).clip(CircleShape).background(hue))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Bar(colors.onSurface, 0.55f)
            Bar(colors.onSurfaceVariant, 0.35f)
        }
        Box(Modifier.width(56.dp).height(10.dp).clip(CircleShape).background(colors.onSurface))
    }
}

@Composable
private fun SampleLines(modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Bar(colors.onSurfaceVariant, 0.3f)
        Box(Modifier.fillMaxWidth(0.6f).height(18.dp).clip(CircleShape).background(colors.onSurface))
        Spacer(Modifier.height(2.dp))
        Bar(colors.onSurfaceVariant, 0.8f)
    }
}

@Composable
private fun Bar(color: Color, share: Float) =
    Box(Modifier.fillMaxWidth(share).height(10.dp).clip(CircleShape).background(color))

private val PreviewShape = RoundedCornerShape(20.dp)
private const val SAMPLE_ROWS = 10

/** Hues for the sample, strong enough for the bend and the colours parting at the rim to show. */
private val SampleHues = listOf(Color(0xFF4F8EF7), Color(0xFFF2A33A), Color(0xFF3DBE8B), Color(0xFFE5646E),
    Color(0xFF9B7BEA))

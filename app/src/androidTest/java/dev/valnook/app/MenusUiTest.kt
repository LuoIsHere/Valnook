package dev.valnook.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.valnook.designsystem.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The shared popup menu: form fields, long lists and action menus. */
class MenusUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun scene(content: @Composable () -> Unit) {
        rule.setContent { ValnookTheme { Box { Column(Modifier.width(360.dp)) { content() } } } }
    }

    private fun item(text: String) = rule.onNode(hasText(text) and hasClickAction())

    @Test fun a_field_menu_is_as_wide_as_the_field_and_checks_the_chosen_option() {
        var selected by mutableStateOf("fixed")
        scene {
            FilledDropdownField("Default time", selected, listOf("now" to "Current time", "fixed" to "Fixed time"),
                { selected = it })
        }
        rule.onNodeWithContentDescription("Default time: Fixed time").performClick()
        val field = rule.onNodeWithTag("input-Default time").getUnclippedBoundsInRoot()
        val chosen = item("Fixed time").assertIsSelected().getUnclippedBoundsInRoot()
        // The menu matches the field; its lines sit inside its 6dp side padding.
        assertEquals((field.right - field.left - 12.dp).value, (chosen.right - chosen.left).value, 1f)
        assertTrue(chosen.bottom - chosen.top >= 48.dp)
        item("Current time").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected)).performClick()
        assertEquals("now", selected)
        rule.onNodeWithText("Current time").assertDoesNotExist()
    }

    @Test fun a_menu_without_room_below_opens_above_its_field_as_far_from_it() {
        val options = listOf("a" to "Alpha", "b" to "Beta")
        rule.setContent {
            ValnookTheme {
                Column(Modifier.width(360.dp).fillMaxHeight()) {
                    FilledDropdownField("Upper", "a", options, {})
                    Spacer(Modifier.weight(1f))
                    FilledDropdownField("Lower", "b", options, {})
                    // Material keeps a menu 48dp clear of the window's edges, else it pins it there instead.
                    Spacer(Modifier.height(96.dp))
                }
            }
        }
        // The menu is a window of its own, so both are measured on the screen.
        fun top(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().positionOnScreen.y
        fun bottom(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().let { it.positionOnScreen.y + it.size.height }
        rule.onNodeWithContentDescription("Upper: Alpha").performClick()
        val below = top(rule.onNode(hasText("Alpha") and isSelected())) - bottom(rule.onNodeWithTag("input-Upper"))
        item("Alpha").performClick()
        rule.onNodeWithContentDescription("Lower: Beta").performClick()
        val above = top(rule.onNodeWithTag("input-Lower")) - bottom(rule.onNode(hasText("Beta") and isSelected()))
        // Either way the chosen line is 6dp of gap plus the menu's 8dp inner padding away from the field.
        with(rule.density) {
            assertEquals(14f, below.toDp().value, 1f)
            assertEquals(14f, above.toDp().value, 1f)
        }
    }

    @Test fun a_long_list_opens_with_the_chosen_option_in_view() {
        val options = (0 until 30).map { "$it" to "Option $it" }
        scene { ChoiceField("Category", "25", options, {}) }
        rule.onNodeWithTag("input-Category").performClick()
        rule.onNode(hasText("Option 25") and isSelected()).assertIsDisplayed()
        rule.onNodeWithText("Option 0").assertIsNotDisplayed()
    }

    @Test fun an_action_menu_runs_its_action_and_leaves_disabled_lines_alone() {
        var open by mutableStateOf(false)
        var renamed = 0
        scene {
            Box {
                TextButton({ open = true }) { Text("More") }
                ValnookMenu(open, { open = false }) {
                    ValnookMenuNote("Add up to nine pictures")
                    ValnookMenuItem("Rename", { renamed++; open = false }, icon = FaIcons.pen)
                    ValnookMenuItem("Not now", { renamed += 10 }, enabled = false)
                    ValnookMenuDivider()
                    ValnookMenuItem("Delete", { open = false }, icon = FaIcons.trash, destructive = true)
                }
            }
        }
        rule.onNodeWithText("More").performClick()
        rule.onNodeWithText("Add up to nine pictures").assertIsDisplayed()
        val line = item("Rename").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
            .getUnclippedBoundsInRoot()
        // Without a field to match, the menu fits its widest line within 200dp to 280dp.
        assertTrue((line.right - line.left + 12.dp).value in 199f..281f)
        item("Not now").assertIsNotEnabled().performClick()
        assertEquals(0, renamed)
        item("Rename").performClick()
        assertEquals(1, renamed)
        rule.onNodeWithText("Delete").assertDoesNotExist()
    }

    @Test fun a_checkbox_line_above_the_options_keeps_the_menu_open() {
        var others by mutableStateOf(false)
        scene {
            FilledDropdownField("Limit source", "", listOf("" to "Own limit") +
                (if (others) listOf("7" to "Card · USD") else emptyList()), {}, menuHeader = {
                ValnookMenuItem("Show other currencies", { others = !others }, leading = { Checkbox(others, null) })
            })
        }
        rule.onNodeWithContentDescription("Limit source: Own limit").performClick()
        rule.onNodeWithText("Card · USD").assertDoesNotExist()
        rule.onNodeWithText("Show other currencies").performClick()
        rule.onNodeWithText("Card · USD").assertIsDisplayed()
        item("Own limit").assertIsSelected()
    }
}
